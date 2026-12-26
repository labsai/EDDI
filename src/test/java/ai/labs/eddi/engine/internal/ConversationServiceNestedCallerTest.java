/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/**
 * Who a turn runs as when a tool call of another turn starts it.
 */
@DisplayName("ConversationService — the caller of a turn a tool call starts")
class ConversationServiceNestedCallerTest {

    private static final String ORIGIN = "https://eddi.example:443";

    /** The bindings are static thread-locals: this is the service's context too. */
    private final CallerIdentityContext context = new CallerIdentityContext(null, null);
    private final ConversationService service = new ConversationEndHarness(mock(IConversationMemoryStore.class)).service;

    @AfterEach
    void clear() {
        context.clear();
    }

    @Test
    @DisplayName("a turn started by a call somebody else approved has no caller")
    void turnStartedUnderForeignApproverHasNoCaller() throws Exception {
        var approver = new CallerIdentity("approver-token", "approver", ORIGIN);

        Callable<CallerIdentity> resumedTurn = context.withIdentity(null,
                context.withApprover(approver, () -> context.callAsApprover(service::callerForTurn)));

        assertNull(resumedTurn.call(), "the approver's identity covers the approved call, not a turn it starts");
    }

    @Test
    @DisplayName("...and none next to the approved call either")
    void turnStartedBesideTheApprovedCallHasNoCaller() throws Exception {
        var approver = new CallerIdentity("approver-token", "approver", ORIGIN);

        assertNull(context.withIdentity(null, context.withApprover(approver, service::callerForTurn)).call());
    }

    @Test
    @DisplayName("a turn started by a call its owner approved runs as the owner")
    void turnStartedByOwnerApprovalRunsAsOwner() throws Exception {
        var owner = new CallerIdentity("owner-token", "owner", ORIGIN);

        CallerIdentity seen = context.withIdentity(owner, () -> context.callAsApprover(service::callerForTurn)).call();

        assertEquals(owner, seen);
    }
}
