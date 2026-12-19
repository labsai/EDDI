/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.a2a;

import ai.labs.eddi.engine.model.Context;

import java.util.Map;

/**
 * How the engine recognises the turns an A2A peer sends, so that the
 * conversation they reach is marked as a peer conversation for good
 * ({@code IConversationMemory#isA2aPeer}).
 * <p>
 * An A2A principal is not a verified user (a2a-protocol.md, File parts): a file
 * a peer sends belongs to its conversation and never reaches a document
 * library, even when the peer authenticated with the same id as a person. The
 * mark is what the library checks — the conversation's provenance cannot be
 * used, because it also decides per-user credentials and approvals, which A2A
 * keeps.
 *
 * @since 6.8.0
 */
public final class A2AConversations {

    /** The task id every A2A turn carries in its input context. */
    public static final String CONTEXT_TASK_ID = A2ATaskHandler.CONTEXT_TASK_ID;

    /**
     * Set in the start context of a conversation an A2A message opens: the start
     * turn carries no task id yet.
     */
    public static final String CONTEXT_PEER = "a2aPeer";

    private A2AConversations() {
    }

    /** Whether {@code context} is that of a turn, or a start, an A2A peer sent. */
    public static boolean isPeerContext(Map<String, Context> context) {
        return context != null && (context.containsKey(CONTEXT_TASK_ID) || context.containsKey(CONTEXT_PEER));
    }
}
