/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.oversight;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The decision-path matchers: which paths record a human's HITL decision, and
 * that deciding it is linear in the path however the caller shapes it.
 */
class AgentOriginatedRequestsPathTest {

    @ParameterizedTest
    @ValueSource(strings = {"agents/c1/resume", "/agents/c1/resume/", "agents/c1/resume/stream", "agents/a/b/resume",
            "groups/g1/conversations/c1/approve", "groups/g1/conversations/c1/approve/stream", "groups/g1/conversations/c1/human-input",
            "groups/g/x/conversations/c/y/approve", "agents/c1;v=1/resume;x=2"})
    void decisionPaths(String path) {
        assertTrue(AgentOriginatedRequests.isDecisionPath(path), path);
        assertTrue(AgentOriginatedRequests.containsDecisionPath("https://eddi.example/" + path + "?x=1"), path);
    }

    @ParameterizedTest
    @ValueSource(strings = {"agents/c1", "agents/resume", "agents/c1/cancel", "agents/c1/resume/other", "agents/c1/stream",
            "groups/g1/conversations/c1/cancel", "groups/g1/conversations/approve", "groups/conversations/c1/approve",
            "groups/g1/conversations/c1/human-input/stream", "agentstore/agents/a1", "hitl/samples/s1", ""})
    void otherPaths(String path) {
        assertFalse(AgentOriginatedRequests.isDecisionPath(path), path);
    }

    @Test
    void anchoredFormNeedsTheResourceFirst() {
        assertFalse(AgentOriginatedRequests.isDecisionPath("x/agents/c1/resume"));
        assertTrue(AgentOriginatedRequests.containsDecisionPath("/x/agents/c1/resume"));
        assertFalse(AgentOriginatedRequests.containsDecisionPath("/x/agents/c1?next=/agents/c1/resume"));
        // the path ends at the first ? or #, even when the query holds another one
        assertTrue(AgentOriginatedRequests.containsDecisionPath("/agents/c1/resume?a=1#frag"));
        assertTrue(AgentOriginatedRequests.containsDecisionPath("/agents/c1/resume?next=a#b?c"));
        assertFalse(AgentOriginatedRequests.isDecisionPath(null));
        assertFalse(AgentOriginatedRequests.containsDecisionPath(null));
    }

    @Test
    void rawUriIsCutAtItsLiteralQueryBeforeDecoding() {
        assertTrue(AgentOriginatedRequests.rawUriContainsDecisionPath("http://eddi:7070/agents/x%3F/../c1/resume"));
        assertTrue(AgentOriginatedRequests.rawUriContainsDecisionPath("http://eddi:7070/Agents/x%23/../c1/RESUME?a=1"));
        assertFalse(AgentOriginatedRequests.rawUriContainsDecisionPath("http://eddi:7070/x/agents/c1?next=/agents/c1/resume"));
        assertFalse(AgentOriginatedRequests.rawUriContainsDecisionPath("http://eddi:7070/agents/c1#/agents/c1/resume"));
        assertFalse(AgentOriginatedRequests.rawUriContainsDecisionPath(null));
        // the decoded form alone was cut at the decoded ?
        assertFalse(AgentOriginatedRequests.containsDecisionPath("http://eddi:7070/agents/x?/../c1/resume"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://agents/api/jobs/7/resume", "https://agents/x/resume", "https://ci.example.com/v2/agents/42/resume/now",
            "https://api.example.com/groups/g/conversations/c/approve/all",
            "https://api.example.com/groups/g/conversations/c/human-input/stream", "https://agents", "https://groups/conversations/c/approve",
            "agents/c1/stream", "https://ci.example.com/agents/42/resume/stream/log"})
    @DisplayName("the pre-send forms judge the path only, and the path must end like the endpoint")
    void hostAndTrailingSegmentsAreNotADecision(String uri) {
        assertFalse(AgentOriginatedRequests.containsDecisionPath(uri), uri);
        assertFalse(AgentOriginatedRequests.rawUriContainsDecisionPath(uri), uri);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://eddi.example/ctx/agents/c1/resume/", "https://eddi.example/agents/c1/resume?next=/x/y",
            "https://eddi.example//agents//c1//resume", "https://eddi.example/agents/c1/resume/stream/",
            "https://eddi.example/ctx/groups/g/conversations/c/approve/stream", "https://eddi.example/groups/g/conversations/c/human-input#f",
            // no scheme: read whole as a path, a leading // included
            "//agents/c1/resume", "eddi:7070/agents/c1/resume",
            // a dot segment is resolved before the request is served
            "https://eddi.example/agents/c1/resume/x/..", "https://eddi.example/agents/c1/resume/./", "/agents/c1/x/../resume/y/..",
            // matrix parameters on the decision segment, an encoded slash in their value
            // decoded
            "https://eddi.example/agents/c1/resume;v=1", "https://eddi.example/agents/c1/resume;v=a/b",
            "https://eddi.example/groups/g/conversations/c/approve;x=1/y"})
    @DisplayName("a decision endpoint stays one behind a context path, a trailing slash, a query, dot segments and matrix parameters")
    void decisionEndpointsInEveryRoutedSpelling(String uri) {
        assertTrue(AgentOriginatedRequests.containsDecisionPath(uri), uri);
        assertTrue(AgentOriginatedRequests.rawUriContainsDecisionPath(uri), uri);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://eddi:7070/agents/c1/%72esume", "http://eddi:7070/agents/c1/resume%2F", "http://eddi:7070/Agents/c1/RESUME/",
            "http://eddi:7070/agents/c1/resume/x/%2e%2e", "http://eddi:7070/agents/c1/resume;a=b%2Fc",
            "http://eddi:7070/groups/g/conversations/c/human%2Dinput", "http://eddi:7070/agents/a%2Fb/resume/stream"})
    @DisplayName("the on-the-wire form decodes the path before judging where it ends")
    void encodedDecisionEndpoints(String rawUri) {
        assertTrue(AgentOriginatedRequests.rawUriContainsDecisionPath(rawUri), rawUri);
    }

    /**
     * The input a backtracking pattern with two open-ended identifier groups is
     * polynomial on: many repetitions of {@code a/conversations/} that never end in
     * a decision segment.
     */
    @Test
    void repeatedSegmentsAreDecidedInLinearTime() {
        String repeated = "groups/a/conversations/" + "a/conversations/".repeat(200_000) + "x";
        String agents = "agents/" + "a/resume/".repeat(200_000) + "x";
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            assertFalse(AgentOriginatedRequests.isDecisionPath(repeated));
            assertFalse(AgentOriginatedRequests.isDecisionPath(agents));
            assertFalse(AgentOriginatedRequests.containsDecisionPath(agents));
            assertTrue(AgentOriginatedRequests.containsDecisionPath(agents + "/resume"));
            assertFalse(AgentOriginatedRequests.containsDecisionPath(repeated));
            assertTrue(AgentOriginatedRequests.containsDecisionPath(repeated + "/approve"));
        });
    }
}
