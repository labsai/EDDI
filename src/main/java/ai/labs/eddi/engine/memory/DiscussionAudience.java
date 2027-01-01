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
        String member = memberTurnOf(memory);
        return member != null ? member : text(memory.getCurrentStep().getData(HANDED_FROM));
    }

    /**
     * The discussion the current step is a member's turn of, or {@code null}. The
     * answer of such a turn goes into the discussion itself.
     */
    public static String memberTurnOf(IConversationMemory memory) {
        return memory == null || memory.getCurrentStep() == null ? null : text(memory.getCurrentStep().getData(MEMBER_OF));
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
     * Whether every turn stored in a conversation may be read by the participants
     * of {@code discussions} when other people are among them. Each of its steps
     * must
     * <ul>
     * <li>carry {@value #CONTEXT_KEY} naming one of them. A step without it is a
     * turn somebody sent into the conversation directly (its user, or the
     * conversation continuing by itself), written for that user alone;</li>
     * <li>have run as a shared one from start to end: recorded shared
     * ({@link #KEY_SHARED}) and never recorded otherwise
     * ({@link #KEY_RAN_FOR_STARTER}). A turn that ran while the starter was the
     * only human had the starter's own memories and accounts. A step that recorded
     * nothing counts as such a turn.</li>
     * </ul>
     * {@code false} for a conversation with no stored step, and for no discussions.
     */
    public static boolean everyTurnSharedWith(ConversationMemorySnapshot snapshot, Set<String> discussions) {
        return everyTurnSharedWith(snapshot, HANDED_FROM, discussions);
    }

    /**
     * As {@link #everyTurnSharedWith}, for a member's own conversation of one of
     * {@code discussions}: each of its turns must be a member's turn of it and have
     * run as a shared one from start to end. A person can join while a discussion
     * goes on; what the member read and said before that was for the starter alone.
     */
    public static boolean everyMemberTurnSharedWith(ConversationMemorySnapshot snapshot, Set<String> discussions) {
        return everyTurnSharedWith(snapshot, MEMBER_OF, discussions);
    }

    private static boolean everyTurnSharedWith(ConversationMemorySnapshot snapshot, String carrier, Set<String> discussions) {
        if (snapshot == null || discussions == null || discussions.isEmpty() || snapshot.getConversationSteps() == null
                || snapshot.getConversationSteps().isEmpty()) {
            return false;
        }
        for (var step : snapshot.getConversationSteps()) {
            if (step == null) {
                return false;
            }
            String discussion = text(stored(step, carrier));
            if (discussion == null || !discussions.contains(discussion) || !recordedShared(step)
                    || stored(step, KEY_RAN_FOR_STARTER) != null) {
                return false;
            }
        }
        return true;
    }

    /** The discussion a stored turn was handed over from, or {@code null}. */
    public static String handedOverFrom(ConversationMemorySnapshot.ConversationStepSnapshot step) {
        return text(stored(step, HANDED_FROM));
    }

    /** Whether a stored turn recorded that other people read its discussion. */
    public static boolean recordedShared(ConversationMemorySnapshot.ConversationStepSnapshot step) {
        return Boolean.TRUE.equals(stored(step, KEY_SHARED));
    }

    /** The value a stored step holds under {@code key}, or {@code null}. */
    public static Object stored(ConversationMemorySnapshot.ConversationStepSnapshot step, String key) {
        if (step.getWorkflows() == null) {
            return null;
        }
        for (var workflow : step.getWorkflows()) {
            if (workflow == null || workflow.getLifecycleTasks() == null) {
                continue;
            }
            for (var result : workflow.getLifecycleTasks()) {
                if (result != null && key.equals(result.getKey())) {
                    // A context value may be read back from the store as a map.
                    return result.getResult() instanceof Map<?, ?> map ? map.get("value") : result.getResult();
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

    /**
     * Step-data key saying that some part of the turn ran while nobody but the
     * starter read the discussion. {@link #KEY_SHARED} is the latest answer and can
     * turn to shared within one step (a person joins while the turn is started, or
     * while it waits for an approval); this one is never taken back.
     */
    static final String KEY_RAN_FOR_STARTER = "discussion:ranForStarterAlone";

    /** Records the turn's answer on its current step. */
    public static void markShared(IConversationMemory memory, boolean shared) {
        if (memory == null || memory.getCurrentStep() == null) {
            return;
        }
        Data<Boolean> data = new Data<>(KEY_SHARED, shared);
        data.setPublic(false);
        memory.getCurrentStep().storeData(data);
        if (!shared) {
            Data<Boolean> ranForStarter = new Data<>(KEY_RAN_FOR_STARTER, true);
            ranForStarter.setPublic(false);
            memory.getCurrentStep().storeData(ranForStarter);
        }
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
