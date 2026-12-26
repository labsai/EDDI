/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ClientContextGuard;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * The group discussion whose participants read what a conversation produces —
 * its <em>audience</em>.
 * <p>
 * A member's turn in a discussion writes into that discussion. So does every
 * conversation the turn hands work to: an agent it converses with, a sub-agent
 * it creates, a discussion it delegates to, a nested sub-group. Their answers
 * go back into the discussion, where its HUMAN members read them. A rule that
 * depends on who is listening (team documents are not for people outside the
 * team, somebody's own files and memories are not for other people) therefore
 * has to follow the work, not stop at the first hand-over.
 * <p>
 * Two carriers, one meaning:
 * <ul>
 * <li>a 1:1 conversation started or continued from a discussion carries the
 * engine-owned context value {@value #CONTEXT_KEY} on the turns that hand-over
 * sends (clients cannot set it, {@link ClientContextGuard});</li>
 * <li>a discussion started from another one stores it as
 * {@code GroupConversation#getOriginGroupConversationId()}, taken from
 * {@link #startedFrom()} when the discussion is created.</li>
 * </ul>
 * It is deliberately not {@code groupConversationId}: that key makes a
 * conversation a <em>member</em> of the discussion (group memory, pricing,
 * continuations, resume rules), which a callee is not.
 */
public final class DiscussionAudience {

    /** Context key of the discussion a hand-over came from. */
    public static final String CONTEXT_KEY = ClientContextGuard.KEY_ORIGIN_GROUP_CONVERSATION_ID;

    private static final String MEMBER_OF = "context:" + ClientContextGuard.KEY_GROUP_CONVERSATION_ID;
    private static final String HANDED_FROM = "context:" + CONTEXT_KEY;

    /**
     * The discussion a discussion created on this thread is started from. Bound by
     * {@link #callStartedFrom} around the call that creates it, as the origin taint
     * and the A2A peer mark are.
     */
    private static final ThreadLocal<String> STARTED_FROM = new ThreadLocal<>();

    private DiscussionAudience() {
    }

    /**
     * The discussion whose participants read what this turn produces: the one the
     * turn is a member's turn of, else the one its work was handed over from, else
     * {@code null} (nobody but the conversation's own user). Read from the current
     * step only, by exact key: the value is written on every turn it applies to,
     * and a later turn the user sends themselves has no audience but them.
     */
    public static String idOf(IConversationMemory memory) {
        if (memory == null || memory.getCurrentStep() == null) {
            return null;
        }
        String member = text(memory.getCurrentStep().getData(MEMBER_OF));
        return member != null ? member : text(memory.getCurrentStep().getData(HANDED_FROM));
    }

    /** As {@link #idOf(IConversationMemory)}, from a start or turn context. */
    public static String idOf(Map<String, Context> context) {
        if (context == null) {
            return null;
        }
        String member = text(context.get(ClientContextGuard.KEY_GROUP_CONVERSATION_ID));
        return member != null ? member : text(context.get(CONTEXT_KEY));
    }

    /**
     * Puts {@code discussionId} into the context of a conversation the work is
     * handed to; nothing for {@code null} or blank.
     */
    public static void mark(Map<String, Context> context, String discussionId) {
        if (context != null && discussionId != null && !discussionId.isBlank()) {
            context.put(CONTEXT_KEY, new Context(Context.ContextType.string, discussionId));
        }
    }

    /**
     * The discussion a discussion created on this thread is started from, or
     * {@code null}.
     */
    public static String startedFrom() {
        return STARTED_FROM.get();
    }

    /**
     * Runs {@code work}; every discussion it creates on this thread is recorded as
     * started from {@code discussionId}. {@code null} or blank binds nothing and
     * keeps what an enclosing call bound.
     */
    public static <T> T callStartedFrom(String discussionId, Callable<T> work) throws Exception {
        if (discussionId == null || discussionId.isBlank()) {
            return work.call();
        }
        String previous = STARTED_FROM.get();
        STARTED_FROM.set(discussionId);
        try {
            return work.call();
        } finally {
            if (previous == null) {
                STARTED_FROM.remove();
            } else {
                STARTED_FROM.set(previous);
            }
        }
    }

    /**
     * Whether every turn stored in a conversation was handed over from one of
     * {@code discussions}: each of its steps carries {@value #CONTEXT_KEY} naming
     * one of them. A step without it is a turn somebody sent into the conversation
     * directly (its user, or the conversation continuing by itself), written for
     * that user alone. {@code false} for a conversation with no stored step, and
     * for no discussions.
     */
    public static boolean everyTurnHandedOverFrom(ConversationMemorySnapshot snapshot, Set<String> discussions) {
        if (snapshot == null || discussions == null || discussions.isEmpty() || snapshot.getConversationSteps() == null
                || snapshot.getConversationSteps().isEmpty()) {
            return false;
        }
        for (var step : snapshot.getConversationSteps()) {
            String handedOverFrom = step == null ? null : handedOverFrom(step);
            if (handedOverFrom == null || !discussions.contains(handedOverFrom)) {
                return false;
            }
        }
        return true;
    }

    private static String handedOverFrom(ConversationMemorySnapshot.ConversationStepSnapshot step) {
        if (step.getWorkflows() == null) {
            return null;
        }
        for (var workflow : step.getWorkflows()) {
            if (workflow == null || workflow.getLifecycleTasks() == null) {
                continue;
            }
            for (var result : workflow.getLifecycleTasks()) {
                if (result != null && HANDED_FROM.equals(result.getKey())) {
                    // A Context, or the map it is read back as from the store.
                    Object value = result.getResult() instanceof Map<?, ?> map ? map.get("value") : result.getResult();
                    return text(value);
                }
            }
        }
        return null;
    }

    /**
     * Step-data key of the turn's answer to "does somebody other than the starter
     * read this discussion?". Written once per turn, where the turn's context is
     * stored ({@code Conversation}), for every turn that has an audience; absent on
     * a turn that has none. What is offered to a turn is decided from it, so the
     * discussion is read once per turn; whatever acts on somebody's own data asks
     * again when it runs, since a person can join while the turn runs.
     */
    public static final String KEY_SHARED = "discussion:sharedWithOtherHumans";

    /** Records the turn's answer on its current step. */
    public static void markShared(IConversationMemory memory, boolean shared) {
        if (memory == null || memory.getCurrentStep() == null) {
            return;
        }
        Data<Boolean> data = new Data<>(KEY_SHARED, shared);
        data.setPublic(false);
        memory.getCurrentStep().storeData(data);
    }

    /**
     * The turn's recorded answer ({@link #KEY_SHARED}), or {@code null} when the
     * turn recorded none.
     */
    public static Boolean markedShared(IConversationMemory memory) {
        if (memory == null || memory.getCurrentStep() == null) {
            return null;
        }
        IData<?> data = memory.getCurrentStep().getData(KEY_SHARED);
        return data != null && data.getResult() instanceof Boolean shared ? shared : null;
    }

    private static String text(Object carrier) {
        Object value = carrier instanceof IData<?> data ? data.getResult() : carrier;
        if (value instanceof Context context) {
            value = context.getValue();
        }
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }
}
