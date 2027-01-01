/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.filters.Filters;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import io.smallrye.mutiny.Uni;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.security.Principal;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An MCP session answers only the account that opened it.
 */
class McpSessionOwnershipTest {

    private static final String SESSION = "c0ffee00-1111-2222-3333-444455556666";

    private SimpleMeterRegistry meters;
    private McpSessionOwnership ownership;
    private long nanos;

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        nanos = 0;
        ownership = new McpSessionOwnership(true, true, "/mcp", "/", Duration.ofMinutes(30), meters, () -> nanos);
    }

    /** One request, with the response it would get. */
    private static final class Exchange {
        final RoutingContext context = mock(RoutingContext.class);
        final HttpServerRequest request = mock(HttpServerRequest.class);
        final HttpServerResponse response = mock(HttpServerResponse.class);
        final MultiMap responseHeaders = MultiMap.caseInsensitiveMultiMap();

        Exchange(HttpMethod method, String path, String principal, String sessionHeader) {
            when(context.normalizedPath()).thenReturn(path);
            when(context.request()).thenReturn(request);
            when(context.response()).thenReturn(response);
            when(request.method()).thenReturn(method);
            when(request.getHeader(McpSessionOwnership.SESSION_HEADER)).thenReturn(sessionHeader);
            when(response.headers()).thenReturn(responseHeaders);
            when(response.setStatusCode(anyInt())).thenReturn(response);
            when(response.putHeader(anyString(), anyString())).thenReturn(response);
            if (principal != null) {
                SecurityIdentity identity = mock(SecurityIdentity.class);
                Principal named = () -> principal;
                when(identity.getPrincipal()).thenReturn(named);
                when(identity.isAnonymous()).thenReturn(false);
                when(context.user()).thenReturn(new QuarkusHttpUser(identity));
            }
        }

        /** The endpoint answers with this status; the headers-end handlers run. */
        @SuppressWarnings("unchecked")
        void answerWithStatus(int status) {
            when(response.getStatusCode()).thenReturn(status);
            ArgumentCaptor<Handler<Void>> onHeaders = ArgumentCaptor.forClass(Handler.class);
            verify(context).addHeadersEndHandler(onHeaders.capture());
            onHeaders.getValue().handle(null);
        }

        /** The exchange ends without an answer, as when the connection is lost. */
        @SuppressWarnings("unchecked")
        void endWithoutAnswer() {
            ArgumentCaptor<Handler<AsyncResult<Void>>> onEnd = ArgumentCaptor.forClass(Handler.class);
            verify(context).addEndHandler(onEnd.capture());
            onEnd.getValue().handle(Future.failedFuture("Connection closed"));
        }

        /** The identity lazy authentication would produce for this request. */
        void defer(String principal) {
            SecurityIdentity identity = mock(SecurityIdentity.class);
            Principal named = () -> principal;
            when(identity.getPrincipal()).thenReturn(named);
            when(identity.isAnonymous()).thenReturn(false);
            when(context.get(QuarkusHttpUser.DEFERRED_IDENTITY_KEY)).thenReturn(Uni.createFrom().item(identity));
        }

        /** Sends the answer's headers, as the server does when it responds. */
        @SuppressWarnings("unchecked")
        void answerWithSession(String session) {
            ArgumentCaptor<Handler<Void>> onHeaders = ArgumentCaptor.forClass(Handler.class);
            verify(context).addHeadersEndHandler(onHeaders.capture());
            if (session != null) {
                responseHeaders.set(McpSessionOwnership.SESSION_HEADER, session);
            }
            onHeaders.getValue().handle(null);
        }

        void assertPassedOn() {
            verify(context).next();
            verify(response, never()).setStatusCode(anyInt());
        }

        void assertNotFound() {
            verify(context, never()).next();
            verify(response).setStatusCode(404);
            verify(response).end(anyString());
        }
    }

    private void open(String principal, String session) {
        Exchange initialize = new Exchange(HttpMethod.POST, "/mcp", principal, null);
        ownership.handle(initialize.context);
        initialize.assertPassedOn();
        initialize.answerWithSession(session);
    }

    @Test
    @DisplayName("the account that opened a session keeps using it")
    void ownerIsServed() {
        open("alice", SESSION);

        Exchange call = new Exchange(HttpMethod.POST, "/mcp", "alice", SESSION);
        ownership.handle(call.context);

        call.assertPassedOn();
    }

    @Test
    @DisplayName("another account naming the session is answered 404, for a call, the event stream and a termination")
    void anotherAccountIsRefused() {
        open("alice", SESSION);

        for (HttpMethod method : new HttpMethod[]{HttpMethod.POST, HttpMethod.GET, HttpMethod.DELETE}) {
            Exchange foreign = new Exchange(method, "/mcp", "mallory", SESSION);
            ownership.handle(foreign.context);
            foreign.assertNotFound();
        }
        assertEquals(3.0, meters.counter(McpSessionOwnership.REFUSED_METRIC).count());

        // The refused termination must not have ended the owner's session.
        Exchange owner = new Exchange(HttpMethod.POST, "/mcp", "alice", SESSION);
        ownership.handle(owner.context);
        owner.assertPassedOn();
    }

    @Test
    @DisplayName("a renewed token of the same account keeps the session: the principal is what is compared")
    void sameAccountNewToken() {
        open("alice", SESSION);

        // A second request builds a new identity object for the same principal name.
        Exchange afterRefresh = new Exchange(HttpMethod.GET, "/mcp", "alice", SESSION);
        ownership.handle(afterRefresh.context);

        afterRefresh.assertPassedOn();
    }

    @Test
    @DisplayName("a session this node has no record of is answered 404 and not counted as an attempt")
    void unknownSessionIsNotFound() {
        Exchange stale = new Exchange(HttpMethod.POST, "/mcp", "alice", SESSION);
        ownership.handle(stale.context);

        stale.assertNotFound();
        assertEquals(0.0, meters.counter(McpSessionOwnership.REFUSED_METRIC).count());
    }

    @Test
    @DisplayName("a request that opens no session records nothing")
    void noSessionOnTheAnswerRecordsNothing() {
        Exchange stateless = new Exchange(HttpMethod.POST, "/mcp", "alice", null);
        ownership.handle(stateless.context);
        stateless.answerWithSession(null);

        Exchange later = new Exchange(HttpMethod.POST, "/mcp", "alice", SESSION);
        ownership.handle(later.context);
        later.assertNotFound();
    }

    @Test
    @DisplayName("an owner's termination ends the record, so the id cannot be picked up afterwards")
    void terminationForgetsTheSession() {
        open("alice", SESSION);

        Exchange end = new Exchange(HttpMethod.DELETE, "/mcp", "alice", SESSION);
        ownership.handle(end.context);
        end.assertPassedOn();
        end.answerWithStatus(204);

        Exchange reuse = new Exchange(HttpMethod.POST, "/mcp", "alice", SESSION);
        ownership.handle(reuse.context);
        reuse.assertNotFound();
    }

    @Test
    @DisplayName("a termination that did not end the session leaves the owner's record: a wrong path, or a refused request")
    void failedTerminationKeepsTheRecord() {
        open("alice", SESSION);

        // Not the endpoint: routing answers 404 and the session stays open.
        Exchange stray = new Exchange(HttpMethod.DELETE, "/mcp/not-an-endpoint", "alice", SESSION);
        ownership.handle(stray.context);
        stray.assertPassedOn();
        verify(stray.context, never()).addHeadersEndHandler(any());

        // The endpoint, but it refused.
        Exchange refused = new Exchange(HttpMethod.DELETE, "/mcp", "alice", SESSION);
        ownership.handle(refused.context);
        refused.answerWithStatus(405);

        Exchange still = new Exchange(HttpMethod.POST, "/mcp", "alice", SESSION);
        ownership.handle(still.context);
        still.assertPassedOn();
    }

    @Test
    @DisplayName("a caller's own session header does not carry them past the owner of a path-named session")
    void ownHeaderDoesNotCoverAnotherPathSession() {
        String alicesLegacy = "legacy-0000-1111";
        Exchange claim = new Exchange(HttpMethod.POST, "/mcp/messages/" + alicesLegacy, "alice", null);
        ownership.handle(claim.context);
        claim.assertPassedOn();
        open("mallory", SESSION);

        Exchange crossed = new Exchange(HttpMethod.POST, "/mcp/messages/" + alicesLegacy, "mallory", SESSION);
        ownership.handle(crossed.context);

        crossed.assertNotFound();
    }

    @Test
    @DisplayName("the first account on an answer owns the session; a later answer cannot re-assign it")
    void anExistingRecordIsNotReplaced() {
        open("alice", SESSION);
        open("mallory", SESSION);

        Exchange foreign = new Exchange(HttpMethod.POST, "/mcp", "mallory", SESSION);
        ownership.handle(foreign.context);
        foreign.assertNotFound();
    }

    @Test
    @DisplayName("the old transport's message path belongs to whoever uses its id first")
    void legacyPathIsClaimedOnFirstUse() {
        Exchange first = new Exchange(HttpMethod.POST, "/mcp/messages/" + SESSION, "alice", null);
        ownership.handle(first.context);
        first.assertPassedOn();

        Exchange foreign = new Exchange(HttpMethod.POST, "/mcp/messages/" + SESSION, "mallory", null);
        ownership.handle(foreign.context);
        foreign.assertNotFound();

        Exchange again = new Exchange(HttpMethod.POST, "/mcp/messages/" + SESSION, "alice", null);
        ownership.handle(again.context);
        again.assertPassedOn();
    }

    private Exchange legacy(String principal, String session) {
        Exchange message = new Exchange(HttpMethod.POST, "/mcp/messages/" + session, principal, null);
        ownership.handle(message.context);
        return message;
    }

    @Test
    @DisplayName("a first use the endpoint did not accept leaves no owner behind")
    void aRejectedFirstUseOwnsNothing() {
        legacy("mallory", SESSION).answerWithStatus(404);

        legacy("alice", SESSION).assertPassedOn();
    }

    @Test
    @DisplayName("an accepted first use owns the session for good: a later error does not drop it")
    void anAcceptedFirstUseStands() {
        legacy("alice", SESSION).answerWithStatus(200);

        Exchange failed = legacy("alice", SESSION);
        failed.assertPassedOn();
        verify(failed.context, never()).addHeadersEndHandler(any());
        legacy("mallory", SESSION).assertNotFound();
    }

    @Test
    @DisplayName("of two requests at once, the refused one does not drop what the accepted one confirmed")
    void aParallelAcceptedUseKeepsTheRecord() {
        Exchange first = legacy("alice", SESSION);
        Exchange second = legacy("alice", SESSION);

        second.answerWithStatus(200);
        first.answerWithStatus(400);

        legacy("mallory", SESSION).assertNotFound();
    }

    @Test
    @DisplayName("a first use that ends without an answer leaves no owner behind; one that was accepted stays when its exchange ends")
    void anUnansweredFirstUseOwnsNothing() {
        legacy("mallory", SESSION).endWithoutAnswer();

        Exchange opener = legacy("alice", SESSION);
        opener.assertPassedOn();
        opener.answerWithStatus(200);
        opener.endWithoutAnswer();

        assertTrue(ownership.isOwner(SESSION, "alice"));
        legacy("mallory", SESSION).assertNotFound();
    }

    @Test
    @DisplayName("an unconfirmed first use is kept for a minute, however often it is looked up; a confirmed one for as long as it is used")
    void anUnconfirmedClaimRunsOut() {
        legacy("mallory", SESSION);
        for (int i = 0; i < 5; i++) {
            nanos += Duration.ofSeconds(11).toNanos();
            legacy("mallory", SESSION).assertPassedOn();
            legacy("alice", SESSION).assertNotFound();
        }
        nanos += Duration.ofSeconds(6).toNanos();

        legacy("alice", SESSION).answerWithStatus(200);
        for (int i = 0; i < 5; i++) {
            nanos += Duration.ofMinutes(20).toNanos();
            assertTrue(ownership.isOwner(SESSION, "alice"));
        }
        nanos += Duration.ofMinutes(36).toNanos();
        assertFalse(ownership.isOwner(SESSION, "alice"));
    }

    @Test
    @DisplayName("an accepted request leaves the time of another account's unconfirmed first use as it is")
    void anAcceptedRequestDoesNotRenewAnotherClaim() {
        Exchange slow = legacy("alice", SESSION);
        nanos += Duration.ofSeconds(61).toNanos();
        legacy("mallory", SESSION).assertPassedOn();
        nanos += Duration.ofSeconds(50).toNanos();
        slow.answerWithStatus(202);
        assertTrue(ownership.isOwner(SESSION, "mallory"));

        nanos += Duration.ofSeconds(11).toNanos();

        assertFalse(ownership.isOwner(SESSION, "mallory"));
        legacy("alice", SESSION).assertPassedOn();
    }

    @Test
    @DisplayName("an accepted request does not take over a record another account made meanwhile, provisional or confirmed")
    void anAcceptedRequestTakesNothingOver() {
        for (boolean confirmed : new boolean[]{false, true}) {
            setUp();
            Exchange first = legacy("mallory", SESSION);
            Exchange second = legacy("mallory", SESSION);
            first.answerWithStatus(404);
            Exchange opener = legacy("alice", SESSION);
            if (confirmed) {
                opener.answerWithStatus(200);
            }

            second.answerWithStatus(200);

            assertTrue(ownership.isOwner(SESSION, "alice"));
            if (!confirmed) {
                opener.answerWithStatus(200);
            }
            legacy("alice", SESSION).assertPassedOn();
            legacy("mallory", SESSION).assertNotFound();
        }
    }

    @Test
    @DisplayName("an id longer than any the server hands out is refused, in the header and in the path, and is not counted")
    void anOverlongIdIsRefused() {
        String overlong = "x".repeat(McpSessionOwnership.MAX_SESSION_ID_LENGTH + 1);

        legacy("alice", overlong).assertNotFound();
        Exchange named = new Exchange(HttpMethod.POST, "/mcp", "alice", overlong);
        ownership.handle(named.context);
        named.assertNotFound();
        assertEquals(0.0, meters.counter(McpSessionOwnership.REFUSED_METRIC).count());
        legacy("alice", "x".repeat(McpSessionOwnership.MAX_SESSION_ID_LENGTH)).assertPassedOn();
    }

    @Test
    @DisplayName("an unsigned request is its own caller and cannot use a signed account's session")
    void anonymousIsNotTheOwner() {
        open("alice", SESSION);

        Exchange unsigned = new Exchange(HttpMethod.POST, "/mcp", null, SESSION);
        ownership.handle(unsigned.context);

        unsigned.assertNotFound();
    }

    @Test
    @DisplayName("with lazy authentication the deferred identity is resolved: signed callers are not all one anonymous owner")
    void deferredIdentityIsResolved() {
        Exchange opening = new Exchange(HttpMethod.POST, "/mcp", null, null);
        opening.defer("alice");
        ownership.handle(opening.context);
        opening.assertPassedOn();
        opening.answerWithSession(SESSION);

        Exchange other = new Exchange(HttpMethod.POST, "/mcp", null, SESSION);
        other.defer("mallory");
        ownership.handle(other.context);
        other.assertNotFound();

        Exchange owner = new Exchange(HttpMethod.POST, "/mcp", null, SESSION);
        owner.defer("alice");
        ownership.handle(owner.context);
        owner.assertPassedOn();
    }

    @Test
    @DisplayName("credentials that nothing resolved own no session and open none that is recorded")
    void unresolvedCredentialsOwnNothing() {
        open("alice", SESSION);

        Exchange unresolved = new Exchange(HttpMethod.POST, "/mcp", null, SESSION);
        when(unresolved.request.getHeader("Authorization")).thenReturn("Bearer something");
        ownership.handle(unresolved.context);
        unresolved.assertNotFound();

        Exchange opening = new Exchange(HttpMethod.POST, "/mcp", null, null);
        when(opening.request.getHeader("Authorization")).thenReturn("Bearer something");
        ownership.handle(opening.context);
        opening.assertPassedOn();
        verify(opening.context, never()).addHeadersEndHandler(any());
    }

    @Test
    @DisplayName("under an HTTP root path the endpoint is checked all the same: another account is refused, the owner is served")
    void endpointBelowAnHttpRootPath() {
        ownership = new McpSessionOwnership(true, true, "mcp/", "/eddi/", Duration.ofMinutes(30), meters);
        Exchange opening = new Exchange(HttpMethod.POST, "/eddi/mcp", "alice", null);
        ownership.handle(opening.context);
        opening.answerWithSession(SESSION);

        Exchange foreign = new Exchange(HttpMethod.POST, "/eddi/mcp", "mallory", SESSION);
        ownership.handle(foreign.context);
        foreign.assertNotFound();

        Exchange foreignLegacy = new Exchange(HttpMethod.POST, "/eddi/mcp/messages/" + SESSION, "mallory", null);
        ownership.handle(foreignLegacy.context);
        foreignLegacy.assertNotFound();

        Exchange own = new Exchange(HttpMethod.POST, "/eddi/mcp", "alice", SESSION);
        ownership.handle(own.context);
        own.assertPassedOn();

        // The owner's termination on the prefixed root ends the record.
        Exchange end = new Exchange(HttpMethod.DELETE, "/eddi/mcp", "alice", SESSION);
        ownership.handle(end.context);
        end.answerWithStatus(200);
        Exchange after = new Exchange(HttpMethod.POST, "/eddi/mcp", "alice", SESSION);
        ownership.handle(after.context);
        after.assertNotFound();

        // The unprefixed spelling is not a way around it, and other paths pass.
        open("alice", "another-session");
        Exchange unprefixed = new Exchange(HttpMethod.POST, "/mcp", "mallory", "another-session");
        ownership.handle(unprefixed.context);
        unprefixed.assertNotFound();
        Exchange elsewhere = new Exchange(HttpMethod.POST, "/eddi/mcpx", "mallory", "another-session");
        ownership.handle(elsewhere.context);
        elsewhere.assertPassedOn();
    }

    @Test
    @DisplayName("paths outside the MCP endpoint are not looked at")
    void otherPathsPass() {
        Exchange other = new Exchange(HttpMethod.POST, "/mcpx", "mallory", SESSION);
        ownership.handle(other.context);
        other.assertPassedOn();

        Exchange api = new Exchange(HttpMethod.GET, "/agentstore/agents", "mallory", SESSION);
        ownership.handle(api.context);
        api.assertPassedOn();
    }

    @Test
    @DisplayName("the filter is registered only when authorization is on and the check is not switched off")
    void registeredOnlyWhenItCanTellCallersApart() {
        Filters filters = mock(Filters.class);

        new McpSessionOwnership(false, true, "/mcp", "/", Duration.ofMinutes(30), meters).register(filters);
        new McpSessionOwnership(true, false, "/mcp", "/", Duration.ofMinutes(30), meters).register(filters);
        verify(filters, never()).register(any(), anyInt());

        ownership.register(filters);
        ArgumentCaptor<Integer> priority = ArgumentCaptor.forClass(Integer.class);
        verify(filters).register(any(), priority.capture());
        assertTrue(priority.getValue() < 100, "must run after authentication (200) and authorization (100)");
    }
}
