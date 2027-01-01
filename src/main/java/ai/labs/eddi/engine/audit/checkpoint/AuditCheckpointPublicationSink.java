/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;

/**
 * Somewhere outside the deployment that checkpoint roots are sent to, so that
 * the newest checkpoints cannot be deleted unnoticed by someone who can write
 * to the database.
 *
 * @since 6.8.0
 */
public interface AuditCheckpointPublicationSink {

    /** Short, stable name: the metric tag and the key of the delivery state. */
    String name();

    /** Whether the sink is switched on. */
    boolean enabled();

    /**
     * Delivers one checkpoint. Called only for a committed checkpoint whose
     * signature and chain verify.
     *
     * @param statement
     *            the exact text the signature covers
     * @param hash
     *            SHA-256 of the statement as hex
     * @throws PublicationException
     *             if the sink did not accept it; the checkpoint is offered again by
     *             the next pass
     */
    void publish(AuditCheckpoint checkpoint, String statement, String hash) throws PublicationException;

    /**
     * A delivery that did not happen. The message is logged and shown in the status
     * endpoint, so it never carries a secret or a response body.
     */
    class PublicationException extends Exception {
        public PublicationException(String message) {
            super(message, null, false, false);
        }
    }
}
