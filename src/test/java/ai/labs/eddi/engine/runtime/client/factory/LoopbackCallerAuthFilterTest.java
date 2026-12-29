/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.client.factory;

import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnOriginTestSupport;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * EDDI's internal loopback calls carried no credentials, so every service that
 * re-enters its own API — the agent wizard, {@code setup-api}, the Platform
 * Operator's write tools, most of {@code McpAdminTools} — answered 401 as soon
 * as {@code authorization.enabled=true}. That is the configuration per-user
 * workspaces require, so the two features were mutually exclusive until this
 * filter existed.
 */
class LoopbackCallerAuthFilterTest {

    private static ClientRequestContext requestWith(MultivaluedMap<String, Object> headers) {
        ClientRequestContext context = mock(ClientRequestContext.class);
        when(context.getHeaders()).thenReturn(headers);
        return context;
    }

    private static LoopbackCallerAuthFilter filterFor(CallerIdentity bound, CallerIdentity captured) {
        CallerIdentityContext context = mock(CallerIdentityContext.class);
        when(context.current()).thenReturn(bound);
        when(context.capture()).thenReturn(captured);
        return new LoopbackCallerAuthFilter(context);
    }

    @Test
    @DisplayName("a request thread's captured token is forwarded")
    void forwardsCapturedToken() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        filterFor(null, new CallerIdentity("tok-123", "alice", "http://127.0.0.1:7070")).filter(requestWith(headers));

        assertEquals("Bearer tok-123", headers.getFirst(HttpHeaders.AUTHORIZATION));
    }

    @Test
    @DisplayName("a bound identity wins over a captured one")
    void boundIdentityWins() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        filterFor(new CallerIdentity("bound-tok", "alice", "http://127.0.0.1:7070"),
                new CallerIdentity("captured-tok", "approver", "http://127.0.0.1:7070")).filter(requestWith(headers));

        // On a HITL resume the request belongs to the approving administrator while the
        // turn belongs to the user who asked. The bound identity is the turn's.
        assertEquals("Bearer bound-tok", headers.getFirst(HttpHeaders.AUTHORIZATION));
    }

    @Test
    @DisplayName("no identity means no header — unchanged behaviour with OIDC off")
    void anonymousAddsNoHeader() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        filterFor(null, null).filter(requestWith(headers));

        assertFalse(headers.containsKey(HttpHeaders.AUTHORIZATION));
    }

    /**
     * A-d3: a turn whose credentials were withheld must not get them back from the
     * live request — the fallback that serves a request thread with no binding.
     */
    @Test
    @DisplayName("a withheld identity adds no header, even when the live request carries a token")
    void withheldIdentityNeverFallsBackToTheRequest() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        CallerIdentity withheld = new CallerIdentity("admin-tok", "admin", "http://127.0.0.1:7070").withoutCredentials();
        filterFor(withheld, new CallerIdentity("admin-tok", "admin", "http://127.0.0.1:7070")).filter(requestWith(headers));

        assertFalse(headers.containsKey(HttpHeaders.AUTHORIZATION));
    }

    /**
     * The filter enforces the withholding itself: the paths that bind an identity
     * strip its token while credentials are withheld, but a binding that still
     * carries one must not be forwarded either.
     */
    @Test
    @DisplayName("withholding wins over a bound identity that still carries a token")
    void withholdingWinsOverABoundToken() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        LoopbackCallerAuthFilter filter = filterFor(new CallerIdentity("fixturefixturefixture", "admin", "http://127.0.0.1:7070"), null);

        CallerIdentityContext.withCredentialsWithheldIf(true, () -> {
            filter.filter(requestWith(headers));
            return null;
        });

        assertFalse(headers.containsKey(HttpHeaders.AUTHORIZATION));
    }

    @Test
    @DisplayName("an identity without a token adds no header")
    void identityWithoutTokenAddsNoHeader() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        filterFor(null, new CallerIdentity(null, "alice", "http://127.0.0.1:7070")).filter(requestWith(headers));

        assertFalse(headers.containsKey(HttpHeaders.AUTHORIZATION));
    }

    @Test
    @DisplayName("an explicit Authorization header is never overwritten")
    void explicitHeaderWins() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        headers.putSingle(HttpHeaders.AUTHORIZATION, "Bearer explicit");
        filterFor(null, new CallerIdentity("tok-123", "alice", "http://127.0.0.1:7070")).filter(requestWith(headers));

        assertEquals("Bearer explicit", headers.getFirst(HttpHeaders.AUTHORIZATION));
    }

    @Test
    @DisplayName("a failure resolving the caller leaves the call unauthenticated rather than breaking it")
    void resolutionFailureIsNotFatal() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        CallerIdentityContext context = mock(CallerIdentityContext.class);
        when(context.current()).thenThrow(new IllegalStateException("no request context"));

        new LoopbackCallerAuthFilter(context).filter(requestWith(headers));

        assertFalse(headers.containsKey(HttpHeaders.AUTHORIZATION));
    }

    /**
     * The internal loopback (MCP admin tools, setup-api) re-enters EDDI with no
     * credential of its own: a tainted request's inner request carries the taint
     * too, so the receiving side refuses or taints exactly as for the outer one —
     * anonymous included.
     */
    @Test
    @DisplayName("a tainted request's loopback carries X-Eddi-Turn-Origin, also without a token")
    void forwardsTheTaint() throws Exception {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            filterFor(null, null).filter(requestWith(headers));
        }

        assertEquals(TurnOrigin.EMAIL, headers.getFirst(TurnOrigin.HEADER));
        assertFalse(headers.containsKey(HttpHeaders.AUTHORIZATION));
    }

    @Test
    @DisplayName("a feed-tainted request's loopback carries the feed taint")
    void forwardsTheFeedTaint() throws Exception {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        try (var request = TurnOriginTestSupport.inboundRequest("Feed")) {
            filterFor(null, null).filter(requestWith(headers));
        }

        assertEquals(TurnOrigin.FEED, headers.getFirst(TurnOrigin.HEADER));
    }

    @Test
    @DisplayName("a loopback states an approval only for the approved call's own conversation, not one it runs inline")
    void approvalOnlyForTheApprovedConversation() throws Exception {
        var protection = SelfUngatingGuard.Protection.ofAgent("agent-1");
        MultivaluedMap<String, Object> own = new MultivaluedHashMap<>();
        MultivaluedMap<String, Object> nested = new MultivaluedHashMap<>();
        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation("conv-a", () -> {
                filterFor(null, null).filter(requestWith(own));
                return null;
            }));
            ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation("conv-b", () -> {
                filterFor(null, null).filter(requestWith(nested));
                return null;
            }));
        }

        assertEquals("true", own.getFirst(TurnOrigin.APPROVED_HEADER));
        assertEquals("false", nested.getFirst(TurnOrigin.APPROVED_HEADER));
    }

    /**
     * The inbound request's approval was given for the MCP call it carries, not for
     * a conversation that call starts: a nested conversation's loopback states only
     * the engine's own approval of a call of that conversation.
     */
    @Test
    @DisplayName("an approved inbound request's approval does not reach a turn it starts: inside conv-b the loopback states false")
    void inboundApprovalNotInheritedInsideATurn() throws Exception {
        var protection = SelfUngatingGuard.Protection.ofAgent("agent-1");
        MultivaluedMap<String, Object> outerBinding = new MultivaluedHashMap<>();
        MultivaluedMap<String, Object> toolCall = new MultivaluedHashMap<>();
        MultivaluedMap<String, Object> turn = new MultivaluedHashMap<>();
        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL);
                var approved = TurnOriginTestSupport.inboundApproved(true)) {
            ApprovedCallScope.run(protection, "conv-a", () -> ApprovedCallScope.inConversation("conv-b", () -> {
                filterFor(null, null).filter(requestWith(outerBinding));
                return null;
            }));
            ApprovedCallScope.inConversation("conv-b", () -> {
                filterFor(null, null).filter(requestWith(toolCall));
                return null;
            });
            // A turn binds its conversation's principal for as long as it runs, tool call
            // or not.
            var principal = new ResolutionPrincipal("bob@contoso.com", ResolutionPrincipal.Provenance.VERIFIED, TurnOrigin.EMAIL);
            new ResolutionPrincipalContext().withPrincipal(principal, () -> {
                filterFor(null, null).filter(requestWith(turn));
                return null;
            }).call();
        }

        assertEquals("false", outerBinding.getFirst(TurnOrigin.APPROVED_HEADER));
        assertEquals("false", toolCall.getFirst(TurnOrigin.APPROVED_HEADER));
        assertEquals("false", turn.getFirst(TurnOrigin.APPROVED_HEADER));
    }

    @Test
    @DisplayName("a direct MCP call that runs no turn passes the inbound approval on to its loopback")
    void inboundApprovalReachesADirectCall() throws Exception {
        MultivaluedMap<String, Object> approvedCall = new MultivaluedHashMap<>();
        MultivaluedMap<String, Object> unapprovedCall = new MultivaluedHashMap<>();
        try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
            try (var approved = TurnOriginTestSupport.inboundApproved(true)) {
                filterFor(null, null).filter(requestWith(approvedCall));
            }
            try (var approved = TurnOriginTestSupport.inboundApproved(false)) {
                filterFor(null, null).filter(requestWith(unapprovedCall));
            }
        }

        assertEquals("true", approvedCall.getFirst(TurnOrigin.APPROVED_HEADER));
        assertEquals("false", unapprovedCall.getFirst(TurnOrigin.APPROVED_HEADER));
    }

    @Test
    @DisplayName("an untainted request's loopback carries no X-Eddi-Turn-Origin")
    void untaintedForwardsNoTaint() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        filterFor(null, null).filter(requestWith(headers));

        assertFalse(headers.containsKey(TurnOrigin.HEADER));
    }

    @Test
    @DisplayName("a loopback call made under somebody else's approval carries the callerless header; any other does not")
    void loopbackUnderAForeignApprovalCarriesTheCallerlessHeader() throws Exception {
        var approver = new CallerIdentity("approver-tok", "approver", "http://127.0.0.1:7070");
        MultivaluedMap<String, Object> approved = new MultivaluedHashMap<>();
        new CallerIdentityContext(null, null).withApprover(approver, () -> {
            filterFor(approver, null).filter(requestWith(approved));
            return null;
        }).call();
        MultivaluedMap<String, Object> plain = new MultivaluedHashMap<>();
        filterFor(approver, null).filter(requestWith(plain));

        assertEquals("true", approved.getFirst(CallerIdentityContext.STARTED_TURNS_CALLERLESS_HEADER));
        assertEquals("Bearer approver-tok", approved.getFirst(HttpHeaders.AUTHORIZATION), "the call itself still authenticates");
        assertFalse(plain.containsKey(CallerIdentityContext.STARTED_TURNS_CALLERLESS_HEADER));
    }
}
