/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime;

import java.util.concurrent.RejectedExecutionException;

/**
 * The {@link IConversationCoordinator} would not take a turn: the
 * conversation's queue is full, the coordinator is at capacity, or the executor
 * refused the submission.
 * <p>
 * The coordinator logs the refusal as one WARN line where it throws this, so
 * every caller has that line and a caller answering it (a REST 503) logs it at
 * DEBUG only. A {@link RejectedExecutionException} on purpose: every surface
 * answers it as it answers backpressure.
 */
public class ConversationQueueRefusedException extends RejectedExecutionException {

    public ConversationQueueRefusedException(String message) {
        super(message);
    }

    public ConversationQueueRefusedException(String message, Throwable cause) {
        super(message);
        initCause(cause);
    }
}
