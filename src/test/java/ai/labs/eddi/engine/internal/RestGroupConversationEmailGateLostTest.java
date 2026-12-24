/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IRestGroupConversation;
import ai.labs.eddi.engine.api.IRestGroupConversation.DiscussRequest;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupErrorEvent;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A discussion that lost its email approval gate can never go on, so the caller
 * must read why instead of "not awaiting" or a generic stream error. The
 * follow-up, continue and approve endpoints are covered next to their other
 * conflicts.
 */
class RestGroupConversationEmailGateLostTest {

    private static final String REASON = IGroupConversationService.GroupEmailGateLostException.MESSAGE;

    private IGroupConversationService groupService;
    private IJsonSerialization jsonSerialization;
    private RestGroupConversation rest;

    @BeforeEach
    void setUp() throws Exception {
        groupService = mock(IGroupConversationService.class);
        jsonSerialization = mock(IJsonSerialization.class);
        var identity = mock(SecurityIdentity.class);
        var ownershipValidator = mock(OwnershipValidator.class);
        when(ownershipValidator.validateAndResolveUserId(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        var hitlAccessGuard = new HitlAccessGuard(identity, ownershipValidator, mock(IConversationDescriptorStore.class),
                mock(IConversationService.class), groupService);
        rest = new RestGroupConversation(groupService, jsonSerialization, identity, ownershipValidator, hitlAccessGuard,
                mock(ResourceAccessGuard.class), new CallerIdentityContext(null, null));
    }

    private void stored(GroupConversationState state) throws Exception {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        gc.setUserId("user-1");
        gc.setState(state);
        when(groupService.readGroupConversation("gc-1")).thenReturn(gc);
    }

    @Test
    void humanInput_is409WithTheReason() throws Exception {
        stored(GroupConversationState.AWAITING_HUMAN_INPUT);
        when(groupService.submitHumanInput(eq("gc-1"), any(), anyString(), any()))
                .thenThrow(new IGroupConversationService.GroupEmailGateLostException());

        Response response = rest.submitHumanInput("group-1", "gc-1", new IRestGroupConversation.HumanInputRequest("user-1", "answer"));

        assertEquals(409, response.getStatus());
        assertEquals(REASON, response.getEntity());
    }

    @Test
    void continueStream_sendsTheReason() throws Exception {
        stored(GroupConversationState.COMPLETED);
        when(groupService.continueDiscussion(eq("gc-1"), any(), any())).thenThrow(new IGroupConversationService.GroupEmailGateLostException());
        var sink = mock(SseEventSink.class);

        rest.continueDiscussionStreaming("group-1", "gc-1", new DiscussRequest("Q", "user-1"), sink, mock(Sse.class, RETURNS_DEEP_STUBS));

        // The continuation runs on the resource's own executor.
        verify(jsonSerialization, timeout(5000)).serialize(new GroupErrorEvent(REASON));
        verify(sink, timeout(5000)).close();
    }

    @Test
    void approveStream_sendsTheReason() throws Exception {
        stored(GroupConversationState.AWAITING_APPROVAL);
        when(groupService.resumeDiscussion(eq("gc-1"), any(), any())).thenThrow(new IGroupConversationService.GroupEmailGateLostException());
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        var request = new GroupApprovalRequest();
        request.setDecision(decision);
        var sink = mock(SseEventSink.class);

        rest.approveGroupPhaseStreaming("group-1", "gc-1", request, sink, mock(Sse.class, RETURNS_DEEP_STUBS));

        verify(jsonSerialization).serialize(new GroupErrorEvent(REASON));
        verify(sink).close();
    }
}
