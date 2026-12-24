/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IRestGroupConversation;
import ai.labs.eddi.engine.api.IRestGroupConversation.AttachmentRef;
import ai.labs.eddi.engine.api.IRestGroupConversation.DiscussRequest;
import ai.labs.eddi.engine.api.IRestGroupConversation.FollowUpRequest;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.OwnershipValidator;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;

import java.security.Principal;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestGroupConversation}.
 */
class RestGroupConversationTest {

    private IGroupConversationService groupService;
    private IJsonSerialization jsonSerialization;
    private SecurityIdentity identity;
    private OwnershipValidator ownershipValidator;
    private RestGroupConversation restGroupConversation;
    private ResourceAccessGuard resourceAccessGuard;

    @BeforeEach
    void setUp() throws Exception {
        groupService = mock(IGroupConversationService.class);
        resourceAccessGuard = mock(ResourceAccessGuard.class);
        jsonSerialization = mock(IJsonSerialization.class);
        identity = mock(SecurityIdentity.class);
        ownershipValidator = mock(OwnershipValidator.class);
        when(ownershipValidator.validateAndResolveUserId(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        var hitlAccessGuard = new HitlAccessGuard(
                identity, ownershipValidator,
                mock(IConversationDescriptorStore.class),
                mock(IConversationService.class),
                groupService);
        restGroupConversation = new RestGroupConversation(
                groupService, jsonSerialization, identity, ownershipValidator, hitlAccessGuard,
                resourceAccessGuard, new CallerIdentityContext(null, null));
    }

    @Nested
    @DisplayName("discuss")
    class Discuss {

        @Test
        @DisplayName("should return 201 with location header on success")
        void successfulDiscussion() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            when(groupService.discuss("group-1", "What is AI?", "user-1", 0)).thenReturn(gc);

            Response response = restGroupConversation.discuss("group-1",
                    new DiscussRequest("What is AI?", "user-1"));

            assertEquals(201, response.getStatus());
            assertNotNull(response.getLocation());
            assertTrue(response.getLocation().toString().contains("gc-1"));
        }

        @Test
        @DisplayName("should use 'anonymous' when userId is null")
        void anonymousUser() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-2");
            when(groupService.discuss("group-1", "Hello", "anonymous", 0)).thenReturn(gc);

            Response response = restGroupConversation.discuss("group-1",
                    new DiscussRequest("Hello", null));

            assertEquals(201, response.getStatus());
            verify(groupService).discuss("group-1", "Hello", "anonymous", 0);
        }

        @Test
        @DisplayName("routes inline attachments through the attachment-aware overload")
        @SuppressWarnings("unchecked")
        void discussWithAttachments() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-3");
            when(groupService.discuss(eq("group-1"), eq("Q"), eq("user-1"), eq(0), isNull(), anyList()))
                    .thenReturn(gc);

            var req = new DiscussRequest("Q", "user-1",
                    List.of(new AttachmentRef("image/png", "aGVsbG8=", null, "a.png")));
            Response response = restGroupConversation.discuss("group-1", req);

            assertEquals(201, response.getStatus());
            ArgumentCaptor<List<Attachment>> captor = ArgumentCaptor.forClass(List.class);
            verify(groupService).discuss(eq("group-1"), eq("Q"), eq("user-1"), eq(0), isNull(), captor.capture());
            assertEquals(1, captor.getValue().size());
            assertEquals("aGVsbG8=", captor.getValue().get(0).getBase64Data());
            assertEquals("image/png", captor.getValue().get(0).getMimeType());
            verify(groupService, never()).discuss("group-1", "Q", "user-1", 0);
        }

        @Test
        @DisplayName("an inline file over eddi.attachments.max-size-bytes is refused before the service sees it")
        void oversizedInlineAttachment_isRefusedAtTheEdge() throws Exception {
            restGroupConversation.maxAttachmentBytes = 4;
            // "aGVsbG8=" decodes to five bytes, one over the limit.
            var req = new DiscussRequest("Q", "user-1", List.of(new AttachmentRef("image/png", "aGVsbG8=", null, "a.png")));

            Response response = restGroupConversation.discuss("group-1", req);

            assertEquals(400, response.getStatus());
            assertTrue(String.valueOf(response.getEntity()).contains("too large"));
            verifyNoInteractions(groupService);
        }

        @Test
        @DisplayName("more inline files than eddi.attachments.max-per-conversation are refused")
        void tooManyInlineAttachments_areRefusedAtTheEdge() throws Exception {
            restGroupConversation.maxAttachmentsPerConversation = 1;
            var file = new AttachmentRef("image/png", "aGVsbG8=", null, "a.png");

            Response response = restGroupConversation.discuss("group-1", new DiscussRequest("Q", "user-1", List.of(file, file)));

            assertEquals(400, response.getStatus());
            verifyNoInteractions(groupService);
        }

        @Test
        @DisplayName("inline files totalling more than max-total-bytes-per-conversation are refused")
        void inlineAttachmentsOverTheConversationTotal_areRefusedAtTheEdge() throws Exception {
            restGroupConversation.maxAttachmentBytesPerConversation = 9;
            var file = new AttachmentRef("image/png", "aGVsbG8=", null, "a.png");

            Response response = restGroupConversation.discuss("group-1", new DiscussRequest("Q", "user-1", List.of(file, file)));

            assertEquals(400, response.getStatus());
            verifyNoInteractions(groupService);
        }

        @Test
        @DisplayName("the streaming start applies the same attachment limits")
        void streaming_oversizedInlineAttachment_isRefused() throws Exception {
            restGroupConversation.maxAttachmentBytes = 4;
            var sink = mock(SseEventSink.class);
            var sse = mock(Sse.class, RETURNS_DEEP_STUBS);

            restGroupConversation.discussStreaming("group-1",
                    new DiscussRequest("Q", "user-1", List.of(new AttachmentRef("image/png", "aGVsbG8=", null, "a.png"))), sink, sse);

            verifyNoInteractions(groupService);
            verify(sink).close();
        }

        @Test
        @DisplayName("a per-user quota refusal at materialization answers 400, not 500")
        void userQuotaRefusal_isA400() throws Exception {
            when(groupService.discuss(eq("group-1"), eq("Q"), eq("user-1"), eq(0), isNull(), anyList()))
                    .thenThrow(new IGroupConversationService.GroupAttachmentRejectedException("user", "store text", null));

            Response response = restGroupConversation.discuss("group-1",
                    new DiscussRequest("Q", "user-1", List.of(new AttachmentRef("image/png", "aGVsbG8=", null, "a.png"))));

            assertEquals(400, response.getStatus());
            assertEquals("Attachment refused: the per-user attachment quota is exhausted.", response.getEntity());
        }

        @Test
        @DisplayName("empty attachments use the plain overload")
        void discussWithEmptyAttachments() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-4");
            when(groupService.discuss("group-1", "Q", "user-1", 0)).thenReturn(gc);

            restGroupConversation.discuss("group-1", new DiscussRequest("Q", "user-1", List.of()));

            verify(groupService).discuss("group-1", "Q", "user-1", 0);
        }

        @Test
        @DisplayName("should return 400 for GroupDepthExceededException")
        void depthExceeded() throws Exception {
            when(groupService.discuss(anyString(), anyString(), anyString(), anyInt()))
                    .thenThrow(new IGroupConversationService.GroupDepthExceededException("Max depth reached"));

            Response response = restGroupConversation.discuss("group-1",
                    new DiscussRequest("Question", "user-1"));

            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("a documentSplit cost refusal is a 409 with both amounts and the stored discussion's id (rt681 library F4)")
        void discussionRefused_isConflictWithIdAndNumbers() throws Exception {
            String gcId = "6b264f9711112222333344ab";
            when(groupService.discuss(anyString(), anyString(), anyString(), anyInt()))
                    .thenThrow(new IGroupConversationService.DiscussionRefusedException(gcId,
                            "Document split refused before any model call: the 4 chapter tasks are estimated at $6.28, "
                                    + "above protocol.maxCostPerDiscussion of $5.00"));

            Response response = restGroupConversation.discuss("6b264f9711112222333344cd", new DiscussRequest("Q", "user-1"));

            assertEquals(409, response.getStatus());
            String body = String.valueOf(response.getEntity());
            assertTrue(body.contains("$6.28") && body.contains("$5.00"), body);
            assertTrue(body.contains(gcId), body);
            // The same refusal ends a continuation whose earlier round answered as
            // COMPLETED:
            // the text must not claim a state it may not have.
            assertFalse(body.contains("FAILED"), body);
            assertEquals("/groups/6b264f9711112222333344cd/conversations/" + gcId, String.valueOf(response.getLocation()));
        }

        @Test
        @DisplayName("should return 404 for ResourceNotFoundException")
        void groupNotFound() throws Exception {
            when(groupService.discuss(anyString(), anyString(), anyString(), anyInt()))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("Group not found"));

            Response response = restGroupConversation.discuss("nonexistent",
                    new DiscussRequest("Question", "user-1"));

            assertEquals(404, response.getStatus());
        }

        @Test
        @DisplayName("should propagate unexpected exceptions")
        void unexpectedException() throws Exception {
            when(groupService.discuss(anyString(), anyString(), anyString(), anyInt()))
                    .thenThrow(new RuntimeException("Unexpected"));

            assertThrows(RuntimeException.class,
                    () -> restGroupConversation.discuss("group-1",
                            new DiscussRequest("Q", "u")));
        }
    }

    @Nested
    @DisplayName("readGroupConversation")
    class ReadGroupConversation {

        @Test
        @DisplayName("should return group conversation")
        void success() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1"); // must belong to the {groupId} in the path (404 otherwise)
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);

            GroupConversation result = restGroupConversation.readGroupConversation("group-1", "gc-1");

            assertEquals("gc-1", result.getId());
        }

        @Test
        @DisplayName("should propagate ResourceNotFoundException")
        void notFound() throws Exception {
            when(groupService.readGroupConversation("gc-missing"))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("Not found"));

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> restGroupConversation.readGroupConversation("group-1", "gc-missing"));
        }

        @Test
        @DisplayName("should propagate ResourceStoreException")
        void storeError() throws Exception {
            when(groupService.readGroupConversation("gc-1"))
                    .thenThrow(new IResourceStore.ResourceStoreException("DB error"));

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> restGroupConversation.readGroupConversation("group-1", "gc-1"));
        }
    }

    @Nested
    @DisplayName("deleteGroupConversation")
    class DeleteGroupConversation {

        @Test
        @DisplayName("should return 200 on successful delete")
        void success() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);

            Response response = restGroupConversation.deleteGroupConversation("group-1", "gc-1");

            assertEquals(200, response.getStatus());
            verify(groupService).deleteGroupConversation("gc-1");
        }

        @Test
        @DisplayName("should propagate ResourceStoreException")
        void storeError() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);
            doThrow(new IResourceStore.ResourceStoreException("Delete failed"))
                    .when(groupService).deleteGroupConversation("gc-1");

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> restGroupConversation.deleteGroupConversation("group-1", "gc-1"));
        }
    }

    @Nested
    @DisplayName("listGroupConversations")
    class ListGroupConversations {

        @Test
        @DisplayName("should return list of conversations")
        void success() throws Exception {
            var gc1 = new GroupConversation();
            gc1.setId("gc-1");
            var gc2 = new GroupConversation();
            gc2.setId("gc-2");
            when(groupService.listGroupConversations("group-1", 0, 10))
                    .thenReturn(List.of(gc1, gc2));

            List<GroupConversation> result = restGroupConversation.listGroupConversations("group-1", 0, 10);

            assertEquals(2, result.size());
        }

        @Test
        @DisplayName("should return empty list when no conversations")
        void empty() throws Exception {
            when(groupService.listGroupConversations("group-1", 0, 10))
                    .thenReturn(List.of());

            List<GroupConversation> result = restGroupConversation.listGroupConversations("group-1", 0, 10);

            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("should propagate ResourceStoreException")
        void storeError() throws Exception {
            when(groupService.listGroupConversations("group-1", 0, 10))
                    .thenThrow(new IResourceStore.ResourceStoreException("DB error"));

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> restGroupConversation.listGroupConversations("group-1", 0, 10));
        }
    }

    @Nested
    @DisplayName("OwnershipValidation")
    class OwnershipValidation {

        @Test
        @DisplayName("should throw ForbiddenException when caller does not own group conversation (read)")
        void readGroupConversation_rejectsNonOwner() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setUserId("other-user");
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).requireOwnerOrAdminStrict(identity, "other-user", "group conversation");

            assertThrows(ForbiddenException.class,
                    () -> restGroupConversation.readGroupConversation("group-1", "gc-1"));
            verify(ownershipValidator, never()).requireOwnerOrAdmin(any(), any(), any());
        }

        @Test
        @DisplayName("L2: reading a record with no owner is refused to a non-admin")
        void readGroupConversation_legacyUnowned_refusedToNonAdmin() throws Exception {
            unownedLegacyRecord();

            assertThrows(ForbiddenException.class, () -> asNonAdmin("mallory").readGroupConversation("group-1", "gc-1"));
        }

        @Test
        @DisplayName("should throw ForbiddenException when caller does not own group conversation (delete)")
        void deleteGroupConversation_rejectsNonOwner() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setUserId("other-user");
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).requireOwnerOrAdminStrict(identity, "other-user", "group conversation");

            assertThrows(ForbiddenException.class,
                    () -> restGroupConversation.deleteGroupConversation("group-1", "gc-1"));
            verify(groupService, never()).deleteGroupConversation(anyString());
        }

        // L9 (security review 2026-10-15): the write paths used the non-strict check,
        // which lets any authenticated caller drive a legacy record that names no
        // owner.

        private GroupConversation unownedLegacyRecord() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setUserId(null);
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);
            return gc;
        }

        private RestGroupConversation asNonAdmin(String name) {
            var caller = mock(SecurityIdentity.class);
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn(name);
            when(caller.getPrincipal()).thenReturn(principal);
            when(caller.hasRole("eddi-admin")).thenReturn(false);
            return new RestGroupConversation(groupService, jsonSerialization, caller, new OwnershipValidator(true),
                    mock(HitlAccessGuard.class), resourceAccessGuard, new CallerIdentityContext(null, null));
        }

        @Test
        @DisplayName("L9: a follow-up on a legacy record with no owner is refused to a non-admin")
        void followUp_legacyUnowned_refusedToNonAdmin() throws Exception {
            unownedLegacyRecord();
            var rest = asNonAdmin("mallory");

            assertThrows(ForbiddenException.class,
                    () -> rest.followUpWithMember("group-1", "gc-1", new IRestGroupConversation.FollowUpRequest("q", "agent-1", null)));
            verify(groupService, never()).followUpWithMember(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("L9: a continuation of a legacy record with no owner is refused to a non-admin")
        void continueDiscussion_legacyUnowned_refusedToNonAdmin() throws Exception {
            unownedLegacyRecord();
            var rest = asNonAdmin("mallory");

            assertThrows(ForbiddenException.class,
                    () -> rest.continueDiscussion("group-1", "gc-1", new IRestGroupConversation.DiscussRequest("q", null)));
            verify(groupService, never()).continueDiscussion(anyString(), anyString(), any());
        }

        @Test
        @DisplayName("L9: a streamed continuation of a legacy record with no owner is refused to a non-admin")
        void continueDiscussionStreaming_legacyUnowned_refusedToNonAdmin() throws Exception {
            unownedLegacyRecord();
            var rest = asNonAdmin("mallory");
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class);

            assertThrows(ForbiddenException.class,
                    () -> rest.continueDiscussionStreaming("group-1", "gc-1", new IRestGroupConversation.DiscussRequest("q", null),
                            eventSink, sse));
            verify(groupService, never()).continueDiscussion(anyString(), anyString(), any());
        }

        @Test
        @DisplayName("L9: the write paths consult the strict check, never the lenient one")
        void writePathsUseTheStrictCheck() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setUserId("user-1");
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).requireOwnerOrAdminStrict(identity, "user-1", "group conversation");

            assertThrows(ForbiddenException.class,
                    () -> restGroupConversation.followUpWithMember("group-1", "gc-1",
                            new IRestGroupConversation.FollowUpRequest("q", "agent-1", null)));
            assertThrows(ForbiddenException.class,
                    () -> restGroupConversation.continueDiscussion("group-1", "gc-1", new IRestGroupConversation.DiscussRequest("q", null)));

            verify(ownershipValidator, never()).requireOwnerOrAdmin(any(), any(), any());
            verify(groupService, never()).followUpWithMember(anyString(), anyString(), anyString());
            verify(groupService, never()).continueDiscussion(anyString(), anyString(), any());
        }

        @Test
        @DisplayName("F6: a legacy record with no owner is not deletable by just any authenticated caller")
        void deleteGroupConversation_legacyUnowned_refusedToNonAdmin() throws Exception {
            var realValidator = new OwnershipValidator(true);
            var caller = mock(SecurityIdentity.class);
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn("mallory");
            when(caller.getPrincipal()).thenReturn(principal);
            when(caller.hasRole("eddi-admin")).thenReturn(false);
            var rest = new RestGroupConversation(groupService, jsonSerialization, caller, realValidator, mock(HitlAccessGuard.class),
                    resourceAccessGuard, new CallerIdentityContext(null, null));
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setUserId(null);
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);

            assertThrows(ForbiddenException.class, () -> rest.deleteGroupConversation("group-1", "gc-1"));
            verify(groupService, never()).deleteGroupConversation(anyString());
        }

        @Test
        @DisplayName("F6: an administrator may still delete a legacy record with no owner")
        void deleteGroupConversation_legacyUnowned_adminAllowed() throws Exception {
            var realValidator = new OwnershipValidator(true);
            var admin = mock(SecurityIdentity.class);
            when(admin.hasRole("eddi-admin")).thenReturn(true);
            var rest = new RestGroupConversation(groupService, jsonSerialization, admin, realValidator, mock(HitlAccessGuard.class),
                    resourceAccessGuard, new CallerIdentityContext(null, null));
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);

            assertEquals(200, rest.deleteGroupConversation("group-1", "gc-1").getStatus());
            verify(groupService).deleteGroupConversation("gc-1");
        }

        @Test
        @DisplayName("should resolve userId via validator during discuss")
        void discuss_resolvesUserId() throws Exception {
            when(ownershipValidator.validateAndResolveUserId(identity, "user-1"))
                    .thenReturn("admin-resolved");
            var gc = new GroupConversation();
            gc.setId("gc-1");
            when(groupService.discuss("group-1", "Hello", "admin-resolved", 0)).thenReturn(gc);

            Response response = restGroupConversation.discuss("group-1",
                    new DiscussRequest("Hello", "user-1"));

            assertEquals(201, response.getStatus());
            verify(groupService).discuss("group-1", "Hello", "admin-resolved", 0);
        }

        @Test
        @DisplayName("should filter list to owned conversations for non-admin users")
        void listGroupConversations_filtersForNonAdmin() throws Exception {
            when(ownershipValidator.isAuthEnabled()).thenReturn(true);
            when(identity.isAnonymous()).thenReturn(false);
            when(identity.hasRole("eddi-admin")).thenReturn(false);
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn("user-1");
            when(identity.getPrincipal()).thenReturn(principal);

            var gc1 = new GroupConversation();
            gc1.setId("gc-1");
            gc1.setUserId("user-1");
            var gc2 = new GroupConversation();
            gc2.setId("gc-2");
            gc2.setUserId("other-user");
            // Even a foreign row the store handed back is dropped by the exact re-check.
            when(groupService.listGroupConversations("group-1", "user-1", 0, 10))
                    .thenReturn(new ArrayList<>(List.of(gc1, gc2)));

            List<GroupConversation> result = restGroupConversation.listGroupConversations("group-1", 0, 10);

            assertEquals(1, result.size());
            assertEquals("gc-1", result.get(0).getId());
            // The owner restriction is part of the query, so index/limit page through
            // the caller's own conversations; filtering a fetched page of everyone's
            // gave non-admins short or empty pages (Workforce history).
            verify(groupService, never()).listGroupConversations("group-1", 0, 10);
        }

        @Test
        @DisplayName("mine=true restricts an admin's listing to their own sessions, in the query")
        void listGroupConversations_mineForAdmin() throws Exception {
            when(ownershipValidator.isAuthEnabled()).thenReturn(true);
            when(identity.isAnonymous()).thenReturn(false);
            lenient().when(identity.hasRole("eddi-admin")).thenReturn(true);
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn("admin-1");
            when(identity.getPrincipal()).thenReturn(principal);

            var own = new GroupConversation();
            own.setId("gc-1");
            own.setUserId("admin-1");
            var foreign = new GroupConversation();
            foreign.setId("gc-2");
            foreign.setUserId("user-1");
            when(groupService.listGroupConversations("group-1", "admin-1", 0, 10))
                    .thenReturn(new ArrayList<>(List.of(own, foreign)));

            List<GroupConversation> result = restGroupConversation.listGroupConversations("group-1", 0, 10, true);

            assertEquals(1, result.size());
            assertEquals("gc-1", result.get(0).getId());
            verify(groupService, never()).listGroupConversations("group-1", 0, 10);
        }

        @Test
        @DisplayName("should return an empty list, not NPE, for an authenticated caller with no principal name")
        void listGroupConversations_namelessCallerOwnsNothing() throws Exception {
            when(ownershipValidator.isAuthEnabled()).thenReturn(true);
            when(identity.isAnonymous()).thenReturn(false);
            when(identity.hasRole("eddi-admin")).thenReturn(false);
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn(null);
            when(identity.getPrincipal()).thenReturn(principal);

            var owned = new GroupConversation();
            owned.setId("gc-1");
            owned.setUserId("user-1");
            // A legacy row with no owner must not match a caller with no name.
            var unowned = new GroupConversation();
            unowned.setId("gc-2");
            lenient().when(groupService.listGroupConversations("group-1", 0, 10))
                    .thenReturn(new ArrayList<>(List.of(owned, unowned)));

            List<GroupConversation> result = restGroupConversation.listGroupConversations("group-1", 0, 10);

            assertTrue(result.isEmpty());
            verify(groupService, never()).listGroupConversations("group-1", 0, 10);
        }
    }

    @Nested
    @DisplayName("PostDiscussionOperations (followup / continue / close)")
    class PostDiscussionOperations {

        private GroupConversation gcInGroup(String groupId) {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId(groupId);
            gc.setUserId("user-1");
            return gc;
        }

        @Test
        @DisplayName("followUp — 404 when conversation belongs to a different group")
        void followUp_groupMismatch_returns404() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("other-group"));

            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("q", "agentA", "user-1"));

            assertEquals(404, response.getStatus());
            verify(groupService, never()).followUpWithMember(any(), any(), any());
            verify(ownershipValidator, never()).requireOwnerOrAdmin(any(), any(), any());
        }

        @Test
        @DisplayName("followUp — 404 when conversation has no group set")
        void followUp_nullGroup_returns404() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1"); // groupId left null
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);

            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("q", "agentA", "user-1"));

            assertEquals(404, response.getStatus());
        }

        @Test
        @DisplayName("followUp — 409 on GroupDiscussionException (wrong state)")
        void followUp_conflict_returns409() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.followUpWithMember("gc-1", "agentA", "q"))
                    .thenThrow(new IGroupConversationService.GroupDiscussionException("not COMPLETED"));

            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("q", "agentA", "user-1"));

            assertEquals(409, response.getStatus());
        }

        @Test
        @DisplayName("followUp — 404 (not 409) when the target agent is not a member")
        void followUp_unknownMember_returns404() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.followUpWithMember("gc-1", "ghost", "q"))
                    .thenThrow(new IGroupConversationService.GroupMemberNotFoundException(
                            "The requested agent is not a member of this group conversation. Available members: {}"));

            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("q", "ghost", "user-1"));

            // A typo'd agent is a client error, not a retryable conflict.
            assertEquals(404, response.getStatus());
            assertFalse(String.valueOf(response.getEntity()).contains("ghost"),
                    "the caller-supplied targetAgentId must not be reflected");
        }

        @Test
        @DisplayName("followUp — 502 (not 409) when the member agent call fails")
        void followUp_agentFailure_returns502() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.followUpWithMember("gc-1", "agentA", "q"))
                    .thenThrow(new IGroupConversationService.GroupExecutionException(
                            "Failed to call agent 'agentA': provider 500"));

            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("q", "agentA", "user-1"));

            // An upstream agent/model failure is a 5xx, not a "conflict — retry".
            assertEquals(502, response.getStatus());
        }

        @Test
        @DisplayName("followUp — 504 (not 409) when the member agent times out")
        void followUp_timeout_returns504() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.followUpWithMember("gc-1", "agentA", "q"))
                    .thenThrow(new IGroupConversationService.GroupTimeoutException(
                            "Follow-up timed out for agent 'agentA'", new TimeoutException()));

            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("q", "agentA", "user-1"));

            assertEquals(504, response.getStatus());
        }

        @Test
        @DisplayName("followUp — 200 and validates ownership before delegating")
        void followUp_success_returns200() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.followUpWithMember("gc-1", "agentA", "q")).thenReturn(gcInGroup("group-1"));

            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("q", "agentA", "user-1"));

            assertEquals(200, response.getStatus());
            // Strict (L9): a follow-up writes the transcript, so a legacy record with no
            // owner is an administrator's to drive.
            verify(ownershipValidator).requireOwnerOrAdminStrict(identity, "user-1", "group conversation");
        }

        @Test
        @DisplayName("continue — 404 when conversation belongs to a different group")
        void continue_groupMismatch_returns404() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("other-group"));

            Response response = restGroupConversation.continueDiscussion("group-1", "gc-1",
                    new DiscussRequest("q", "user-1"));

            assertEquals(404, response.getStatus());
            verify(groupService, never()).continueDiscussion(any(), any(), any());
        }

        @Test
        @DisplayName("continue — 200 on success")
        void continue_success_returns200() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.continueDiscussion("gc-1", "q", null)).thenReturn(gcInGroup("group-1"));

            Response response = restGroupConversation.continueDiscussion("group-1", "gc-1",
                    new DiscussRequest("q", "user-1"));

            assertEquals(200, response.getStatus());
        }

        @Test
        @DisplayName("continue — 409 with both amounts and the discussion id when the PLAN phase refuses on cost")
        void continue_discussionRefused_returns409WithIdAndNumbers() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.continueDiscussion("gc-1", "q", null))
                    .thenThrow(new IGroupConversationService.DiscussionRefusedException("6b264f9711112222333344ab",
                            "Document split refused before any model call: estimated at $6.28, above protocol.maxCostPerDiscussion of $5.00"));

            Response response = restGroupConversation.continueDiscussion("group-1", "gc-1",
                    new DiscussRequest("q", "user-1"));

            assertEquals(409, response.getStatus());
            String body = String.valueOf(response.getEntity());
            assertTrue(body.contains("$6.28") && body.contains("$5.00"), body);
            assertTrue(body.contains("6b264f9711112222333344ab"), body);
        }

        @Test
        @DisplayName("continue — 502 (not 409) when a member agent fails mid-round")
        void continue_agentFailure_returns502() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.continueDiscussion("gc-1", "q", null))
                    .thenThrow(new IGroupConversationService.GroupExecutionException(
                            "Group discussion failed: provider 500"));

            Response response = restGroupConversation.continueDiscussion("group-1", "gc-1",
                    new DiscussRequest("q", "user-1"));

            assertEquals(502, response.getStatus());
        }

        @Test
        @DisplayName("continue — 504 (not 409) when a member agent times out mid-round")
        void continue_timeout_returns504() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.continueDiscussion("gc-1", "q", null))
                    .thenThrow(new IGroupConversationService.GroupTimeoutException(
                            "timed out", new TimeoutException()));

            Response response = restGroupConversation.continueDiscussion("group-1", "gc-1",
                    new DiscussRequest("q", "user-1"));

            assertEquals(504, response.getStatus());
        }

        @Test
        @DisplayName("continue — still 409 for a genuine state/concurrency conflict")
        void continue_stateConflict_returns409() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.continueDiscussion("gc-1", "q", null))
                    .thenThrow(new IGroupConversationService.GroupDiscussionException("not COMPLETED"));

            Response response = restGroupConversation.continueDiscussion("group-1", "gc-1",
                    new DiscussRequest("q", "user-1"));

            assertEquals(409, response.getStatus());
        }

        @Test
        @DisplayName("follow-up and continue — a lost email gate is a 409 that says why")
        void lostEmailGate_returns409WithTheReason() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.followUpWithMember("gc-1", "agentA", "q")).thenThrow(new IGroupConversationService.GroupEmailGateLostException());
            when(groupService.continueDiscussion("gc-1", "q", null)).thenThrow(new IGroupConversationService.GroupEmailGateLostException());

            for (Response response : List.of(
                    restGroupConversation.followUpWithMember("group-1", "gc-1", new FollowUpRequest("q", "agentA", "user-1")),
                    restGroupConversation.continueDiscussion("group-1", "gc-1", new DiscussRequest("q", "user-1")))) {
                assertEquals(409, response.getStatus());
                assertEquals(IGroupConversationService.GroupEmailGateLostException.MESSAGE, response.getEntity());
            }
        }

        @Test
        @DisplayName("close — 404 when conversation belongs to a different group")
        void close_groupMismatch_returns404() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("other-group"));

            Response response = restGroupConversation.closeGroupConversation("group-1", "gc-1");

            assertEquals(404, response.getStatus());
            verify(groupService, never()).closeGroupConversation(any());
        }

        @Test
        @DisplayName("close — 409 on GroupDiscussionException (wrong state / in progress)")
        void close_conflict_returns409() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.closeGroupConversation("gc-1"))
                    .thenThrow(new IGroupConversationService.GroupDiscussionException("in progress"));

            Response response = restGroupConversation.closeGroupConversation("group-1", "gc-1");

            assertEquals(409, response.getStatus());
        }

        @Test
        @DisplayName("close — 500 on genuine store failure (not 409)")
        void close_storeError_returns500() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.closeGroupConversation("gc-1"))
                    .thenThrow(new IResourceStore.ResourceStoreException("DB down"));

            // ResourceStoreException falls through to the generic mapper (500), not 409
            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> restGroupConversation.closeGroupConversation("group-1", "gc-1"));
        }

        @Test
        @DisplayName("close — 200 on success")
        void close_success_returns200() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            when(groupService.closeGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));

            Response response = restGroupConversation.closeGroupConversation("group-1", "gc-1");

            assertEquals(200, response.getStatus());
        }

        // --- merge-review fixes ---

        @Test
        @DisplayName("followUp — 400 (not 500) when targetAgentId is missing")
        void followUp_missingTargetAgentId_returns400() throws Exception {
            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("what did you mean?", null, "user-1"));

            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("followUp — 400 when question is blank")
        void followUp_blankQuestion_returns400() throws Exception {
            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("  ", "agentA", "user-1"));

            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("continue — 400 when question is blank")
        void continue_blankQuestion_returns400() throws Exception {
            Response response = restGroupConversation.continueDiscussion("group-1", "gc-1",
                    new DiscussRequest("", "user-1"));

            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("continue — attachments are rejected with 400, never silently dropped")
        void continue_rejectsAttachments() throws Exception {
            // A continuation cannot share NEW files: the fan-out grants/injects attachments
            // only on a member's first-ever turn, and on a continuation every member
            // conversation already exists. Reject explicitly instead of pretending.
            var req = new DiscussRequest("round two", "user-1",
                    List.of(new AttachmentRef("image/png", "aGVsbG8=", null, "diagram.png")));

            Response response = restGroupConversation.continueDiscussion("group-1", "gc-1", req);

            assertEquals(400, response.getStatus());
            verify(groupService, never()).continueDiscussion(any(), any(), any());
        }

        @Test
        @DisplayName("delete — 409 (not 500) when another operation is in flight")
        void delete_operationInProgress_returns409() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("group-1"));
            doThrow(new IGroupConversationService.GroupDiscussionException(
                    "Cannot delete: another operation is already in progress for this group conversation"))
                    .when(groupService).deleteGroupConversation("gc-1");

            Response response = restGroupConversation.deleteGroupConversation("group-1", "gc-1");

            assertEquals(409, response.getStatus());
            // The raw exception text must not reach the client (CodeQL: information
            // exposure through an error message) — the body is curated.
            assertFalse(String.valueOf(response.getEntity()).contains("Cannot delete:"),
                    "the raw exception message must not be echoed to the caller");
        }

        @Test
        @DisplayName("malformed id — the storage layer's raw payload is never reflected back")
        void malformedId_doesNotReflectThePayload() throws Exception {
            // Mongo's ObjectId parser puts the RAW caller string in its message. Echoing it
            // (directly, or via the global IllegalArgumentException mapper) is an arbitrary
            // reflected-value sink.
            String payload = "<script>alert(1)</script>";
            when(groupService.readGroupConversation(payload))
                    .thenThrow(new IllegalArgumentException(
                            "invalid hexadecimal representation of an ObjectId: [" + payload + "]"));

            Response response = restGroupConversation.followUpWithMember("group-1", payload,
                    new FollowUpRequest("q", "Analyst", "user-1"));

            assertEquals(404, response.getStatus(), "a malformed id cannot name a conversation");
            assertFalse(String.valueOf(response.getEntity()).contains("script"),
                    "the caller-supplied payload must never be reflected back");
            assertFalse(String.valueOf(response.getEntity()).contains("ObjectId"),
                    "the storage layer's raw message must never be reflected back");
        }

        @Test
        @DisplayName("group mismatch — the thrown 404's MESSAGE carries no groupId (read/delete surface it via the mapper)")
        void groupMismatch_exceptionMessageIsCurated() throws Exception {
            // readGroupConversation/deleteGroupConversation sneakyThrow this exception; the
            // global ResourceNotFoundExceptionMapper echoes getLocalizedMessage() into the
            // body. So the MESSAGE itself — not just the curated bodies of the endpoints
            // that build their own Response — has to be free of caller input.
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("other-group"));

            var thrown = assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> restGroupConversation.readGroupConversation("group-1", "gc-1"));

            assertFalse(String.valueOf(thrown.getMessage()).contains("group-1"),
                    "the exception message reaches the client via the mapper — it must not embed the groupId");
        }

        @Test
        @DisplayName("group mismatch — 404 body does not reflect the caller-supplied groupId")
        void groupMismatch_doesNotReflectGroupId() throws Exception {
            when(groupService.readGroupConversation("gc-1")).thenReturn(gcInGroup("other-group"));

            Response response = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("q", "Analyst", "user-1"));

            assertEquals(404, response.getStatus());
            assertFalse(String.valueOf(response.getEntity()).contains("group-1"),
                    "the caller-supplied groupId must not be reflected back (CodeQL reflected-value)");
        }
    }

    /**
     * The request-body ceilings are declared as Bean Validation constraints on the
     * JAX-RS <em>interface</em> ({@code IRestGroupConversation}), and nothing in
     * this repo can prove Quarkus wires interface-declared parameter constraints
     * onto the implementing resource without booting the HTTP layer. These pin the
     * resource's own enforcement, so the ceilings hold whether or not the
     * interceptor fires: a group question is fanned out to every member agent in
     * every phase, so an unbounded one is an amplification surface, and a null body
     * used to NPE straight into a 500.
     */
    @Nested
    @DisplayName("request-body ceilings are enforced by the resource itself")
    class RequestBodyCeilings {

        private String oversizedQuestion() {
            return "x".repeat(IRestGroupConversation.MAX_QUESTION_CHARS + 1);
        }

        @Test
        @DisplayName("discuss rejects an oversized question with 400 and never starts a discussion")
        void discussRejectsOversizedQuestion() throws Exception {
            Response response = restGroupConversation.discuss("group-1",
                    new DiscussRequest(oversizedQuestion(), "user-1"));

            assertEquals(400, response.getStatus());
            verifyNoInteractions(groupService);
        }

        @Test
        @DisplayName("discuss accepts a question exactly at the ceiling")
        void discussAcceptsQuestionAtTheCeiling() throws Exception {
            String atCeiling = "x".repeat(IRestGroupConversation.MAX_QUESTION_CHARS);
            var gc = new GroupConversation();
            gc.setId("gc-1");
            when(groupService.discuss("group-1", atCeiling, "user-1", 0)).thenReturn(gc);

            Response response = restGroupConversation.discuss("group-1", new DiscussRequest(atCeiling, "user-1"));

            assertEquals(201, response.getStatus(), "the bound is inclusive — it must not reject legitimate input");
        }

        @Test
        @DisplayName("discuss rejects a null body with 400 rather than NPE-ing into a 500")
        void discussRejectsNullBody() throws Exception {
            Response response = restGroupConversation.discuss("group-1", null);

            assertEquals(400, response.getStatus());
            verifyNoInteractions(groupService);
        }

        @Test
        @DisplayName("discuss rejects an oversized userId")
        void discussRejectsOversizedUserId() throws Exception {
            Response response = restGroupConversation.discuss("group-1",
                    new DiscussRequest("Q", "u".repeat(IRestGroupConversation.MAX_IDENTIFIER_CHARS + 1)));

            assertEquals(400, response.getStatus());
            verifyNoInteractions(groupService);
        }

        @Test
        @DisplayName("continueDiscussion rejects an oversized question")
        void continueRejectsOversizedQuestion() throws Exception {
            Response response = restGroupConversation.continueDiscussion("group-1", "gc-1",
                    new DiscussRequest(oversizedQuestion(), "user-1"));

            assertEquals(400, response.getStatus());
            verifyNoInteractions(groupService);
        }

        @Test
        @DisplayName("followUpWithMember rejects an oversized question and an oversized targetAgentId")
        void followUpRejectsOversizedFields() throws Exception {
            Response oversizedQuestion = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest(oversizedQuestion(), "Analyst", "user-1"));
            assertEquals(400, oversizedQuestion.getStatus());

            Response oversizedTarget = restGroupConversation.followUpWithMember("group-1", "gc-1",
                    new FollowUpRequest("Q", "a".repeat(IRestGroupConversation.MAX_IDENTIFIER_CHARS + 1), "user-1"));
            assertEquals(400, oversizedTarget.getStatus());

            verifyNoInteractions(groupService);
        }
    }

    @Nested
    @DisplayName("group USE gate (H1)")
    class GroupUseGate {

        @Test
        @DisplayName("discuss refuses a caller without USE on the group before any member runs")
        void discussRequiresUse() throws Exception {
            doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess("group-1", "group");

            assertThrows(ForbiddenException.class,
                    () -> restGroupConversation.discuss("group-1", new DiscussRequest("Q", "user-1")));

            verify(groupService, never()).discuss(any(), any(), any(), anyInt());
            verify(groupService, never()).discuss(any(), any(), any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("discuss checks USE on exactly the group in the path")
        void discussChecksPathGroup() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-9");
            when(groupService.discuss("group-1", "Q", "user-1", 0)).thenReturn(gc);

            restGroupConversation.discuss("group-1", new DiscussRequest("Q", "user-1"));

            verify(resourceAccessGuard).requireUseAccess("group-1", "group");
        }

        @Test
        @DisplayName("streaming discuss refuses with a 403 before the stream starts, and starts nothing")
        void streamingRequiresUse() throws Exception {
            doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess("group-1", "group");
            var sink = mock(SseEventSink.class);
            var sse = mock(Sse.class, RETURNS_DEEP_STUBS);

            assertThrows(ForbiddenException.class,
                    () -> restGroupConversation.discussStreaming("group-1", new DiscussRequest("Q", "user-1"), sink, sse));

            verify(groupService, never()).startAndDiscussAsync(any(), any(), any(), any());
            verify(groupService, never()).startAndDiscussAsync(any(), any(), any(), any(), any());
            verify(sink, never()).send(any());
        }

        @Test
        @DisplayName("a continuation round re-checks USE — owning the transcript is not enough")
        void continueRequiresUse() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setUserId("user-1");
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);
            doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess("group-1", "group");

            assertThrows(ForbiddenException.class, () -> restGroupConversation.continueDiscussion("group-1", "gc-1",
                    new DiscussRequest("q", "user-1")));

            verify(groupService, never()).continueDiscussion(any(), any(), any());
        }
    }
}
