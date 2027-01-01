/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.engine.memory.IConversationMemory;

import java.time.Duration;
import java.util.OptionalLong;

/**
 * How long work on a document may hold the turn it runs in.
 * <p>
 * Drawing pages, describing figures and transcribing audio come before the
 * model call that answers the user, and each has a time limit of its own (30 to
 * 120 seconds) that knows nothing of the turn's. A turn is abandoned after
 * {@code systemRuntime.agentTimeoutInSeconds} (60 by default), so work that
 * took its own limit lost the whole turn: no answer, and the model never asked.
 * <p>
 * Such work gets <b>half of what the turn has left</b> when it starts, and
 * never more than its own limit. Half, because the rest must hold a model call
 * whose length is not known: a fixed reserve would leave nothing to work with
 * in a short turn and needlessly little to a long one, and several such steps
 * in one turn each still leave time for what follows. What does not fit becomes
 * a placeholder the model can read.
 */
public final class DocumentTurnTime {

    private DocumentTurnTime() {
    }

    /**
     * The share of the running turn one piece of document work may take, or
     * {@code null} when nothing says how long the turn has.
     */
    public static Duration share(IConversationMemory memory) {
        Duration left = left(memory);
        return left == null ? null : left.dividedBy(2);
    }

    /**
     * All the time the running turn has left, or {@code null} when nothing says how
     * long it has.
     */
    static Duration left(IConversationMemory memory) {
        if (memory == null) {
            return null;
        }
        Long left = null;
        OptionalLong abandonedAt = memory.getTurnAbandonedAtEpochMs();
        if (abandonedAt != null && abandonedAt.isPresent()) {
            left = abandonedAt.getAsLong() - System.currentTimeMillis();
        }
        TurnDeadline deadline = memory.getTurnDeadline();
        if (deadline != null) {
            long asked = deadline.remainingAfterReserveMs();
            left = left == null ? asked : Math.min(left, asked);
        }
        return left == null ? null : Duration.ofMillis(Math.max(0, left));
    }

    /** The shorter of {@code limit} and {@link #share}. */
    public static Duration atMost(Duration limit, IConversationMemory memory) {
        Duration share = share(memory);
        return share == null || share.compareTo(limit) >= 0 ? limit : share;
    }
}
