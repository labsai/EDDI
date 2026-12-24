/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

/**
 * Tells {@link ConnectionResolver#resolveForIngestion} whose account a stored
 * ingestion source reads, from the knowledge base as it is saved now.
 */
public interface PersonalSourceLookup {

    /**
     * @param owner
     *            the verified user who saved the source
     * @param connection
     *            the connection name the source is saved with
     */
    record PersonalSource(String owner, String connection) {
    }

    /**
     * @throws ConnectionException
     *             when the source is gone, no longer reads its owner's account, or
     *             has no owner
     */
    PersonalSource require(IngestionSourceRef source);
}
