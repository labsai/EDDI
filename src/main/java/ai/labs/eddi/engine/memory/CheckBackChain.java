/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ClientContextGuard;

import java.util.Map;
import java.util.concurrent.Callable;

/**
 * How the place of a turn in a chain of check-backs ({@code schedule_followup})
 * reaches a group discussion that turn starts.
 * <p>
 * A turn a check-back started carries which check-back in a row it is
 * ({@value #CONTEXT_KEY}), and the booking tool counts on from it. Work the
 * turn hands to another agent inherits the number through the hand-over
 * context. A discussion it starts ({@code delegate_to_group}, and a nested
 * sub-group of that discussion) inherits it here: bound around the call that
 * creates the discussion, stored on it
 * ({@code GroupConversation#getFollowUpDepth()}) and given to every member
 * turn. Without it the count would start again at the group, and a member could
 * book the next check-back without end.
 */
public final class CheckBackChain {

    /** Context key of a turn's place in the chain. */
    public static final String CONTEXT_KEY = ClientContextGuard.KEY_FOLLOW_UP_DEPTH;

    /** The depth a discussion created on this thread is started at. */
    private static final ThreadLocal<Integer> STARTED_AT = new ThreadLocal<>();

    private CheckBackChain() {
    }

    /**
     * The chain depth a discussion created on this thread inherits, or {@code null}
     * when no check-back led to it.
     */
    public static Integer startedAt() {
        return STARTED_AT.get();
    }

    /**
     * Runs {@code work}; every discussion it creates on this thread inherits
     * {@code depth}. {@code null} or a depth below 1 binds nothing and keeps what
     * an enclosing call bound.
     */
    public static <T> T callStartedAt(Integer depth, Callable<T> work) throws Exception {
        if (depth == null || depth < 1) {
            return work.call();
        }
        Integer previous = STARTED_AT.get();
        STARTED_AT.set(depth);
        try {
            return work.call();
        } finally {
            if (previous == null) {
                STARTED_AT.remove();
            } else {
                STARTED_AT.set(previous);
            }
        }
    }

    /**
     * Puts {@code depth} into a member turn's context; nothing for {@code null} or
     * a depth below 1.
     */
    public static void put(Map<String, Context> context, Integer depth) {
        if (context != null && depth != null && depth >= 1) {
            context.put(CONTEXT_KEY, new Context(Context.ContextType.string, String.valueOf(depth)));
        }
    }
}
