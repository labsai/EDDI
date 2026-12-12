/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthDeletedRows;

/** The Agent Health store could not do what it was asked. */
public class HealthStoreException extends RuntimeException {

    private final transient HealthDeletedRows mayHaveDeleted;

    public HealthStoreException(String message, Throwable cause) {
        this(message, cause, null);
    }

    /**
     * A delete that failed after it may already have removed rows.
     *
     * @param mayHaveDeleted
     *            the rows it removed before failing, as far as known, with the
     *            (agent, day) pairs of every row it may have removed — whose daily
     *            rows the caller must still have recomputed — or {@code null}
     */
    public HealthStoreException(String message, Throwable cause, HealthDeletedRows mayHaveDeleted) {
        super(message, cause);
        this.mayHaveDeleted = mayHaveDeleted;
    }

    /**
     * For a failed delete: the (agent, day) pairs of the rows it may have removed
     * before failing (their days known), or {@code null} when nothing was known to
     * be at stake.
     */
    public HealthDeletedRows mayHaveDeleted() {
        return mayHaveDeleted;
    }
}
