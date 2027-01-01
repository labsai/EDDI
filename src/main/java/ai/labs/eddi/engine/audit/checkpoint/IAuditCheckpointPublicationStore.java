/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointDelivery;

import java.util.Optional;

/**
 * Which checkpoints each publication sink has delivered, on MongoDB and
 * PostgreSQL.
 * <p>
 * A delivery queue and nothing more (see {@link AuditCheckpointDelivery}): it
 * lives in the same database as the checkpoints, so it is no evidence of
 * anything.
 *
 * @since 6.8.0
 */
public interface IAuditCheckpointPublicationStore {

    /** The delivery with the highest checkpoint number for this sink. */
    Optional<AuditCheckpointDelivery> latest(String sink);

    /** The delivery of this checkpoint number to this sink. */
    Optional<AuditCheckpointDelivery> byNumber(String sink, long number);

    /**
     * Records a delivery, replacing an earlier one of the same sink and number (a
     * checkpoint that was deleted and signed again under its number is delivered
     * again).
     */
    void record(AuditCheckpointDelivery delivery);

    /**
     * Removes this sink's deliveries of numbers above {@code number} (all of them
     * for a negative number). Used when the stored chain no longer matches what was
     * delivered, so that the replay of the stored chain is what the next pass
     * resumes from.
     */
    void deleteAbove(String sink, long number);
}
