/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a sender role's tool ceiling refuses beyond the tool's name: the group
 * continuation tools, and requests that start another conversation.
 */
@DisplayName("TurnToolCeiling — spawning names and conversation-starting requests")
class TurnToolCeilingRequestTest {

    private final ResolutionPrincipalContext principals = new ResolutionPrincipalContext();

    @AfterEach
    void tearDown() {
        principals.clear();
    }

    private void underCeiling(Set<String> tools) {
        principals.bind(new ResolutionPrincipal("email:x:ann@customer-a.com", Provenance.SELF_ASSERTED, TurnOrigin.EMAIL, tools));
    }

    @Test
    @DisplayName("a role that names a group continuation tool does not get it")
    void groupContinuationToolsAreNeverPermitted() {
        Set<String> ceiling = Set.of("followup_with_member", "continue_group_discussion", "kb_search");
        assertFalse(TurnToolCeiling.permits(ceiling, "followup_with_member"));
        assertFalse(TurnToolCeiling.permits(ceiling, "eddi_continue_group_discussion"));
        assertTrue(TurnToolCeiling.permits(ceiling, "kb_search"));
        assertTrue(TurnToolCeiling.permits(null, "followup_with_member"));
    }

    @Test
    @DisplayName("under a ceiling, a write that starts or runs a conversation is refused whatever the call is named")
    void conversationStartingRequestsAreRefused() {
        underCeiling(Set.of("delegate"));
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/agents/child/start")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/agents/conv-1")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/agents/conv-1/rerun")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/agents/conv-1/stream")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/agents/conv-1/resume/stream")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/groups/g1/conversations")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/a2a/agents/x")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/schedulestore/schedules")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/v1/chat/completions")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/agents/managed/intent/user")).isPresent());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/groupstore/groups/g1/workspace/backlog")).isPresent());
        // reads and unrelated endpoints are untouched
        assertTrue(TurnToolCeiling.refuseRequest("GET", URI.create("http://localhost:7070/agents/conv-1")).isEmpty());
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("https://api.example.org/items")).isEmpty());
    }

    @Test
    @DisplayName("without a ceiling nothing changes")
    void noCeilingNoRefusal() {
        assertTrue(TurnToolCeiling.refuseRequest("POST", URI.create("http://localhost:7070/agents/child/start")).isEmpty());
        assertTrue(TurnToolCeiling.refuseDelegation().isEmpty());
    }

    @Test
    @DisplayName("under a ceiling, an A2A delegation is refused")
    void a2aDelegationIsRefused() {
        underCeiling(Set.of("peer"));
        assertTrue(TurnToolCeiling.refuseDelegation().isPresent());
    }
}
