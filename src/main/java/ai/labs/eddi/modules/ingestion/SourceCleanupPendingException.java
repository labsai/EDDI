/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

/**
 * A run of a source is refused because a removal is still owed, at the location
 * the run would write to, for an earlier source of the same id but the other
 * kind — an upload source replaced by a crawl, or the reverse (#1179).
 *
 * <p>
 * Both share one state key, and vectors are tagged by that key alone, so once
 * the replacement has written anything the owed removal could no longer tell
 * its chunks from the old source's. The removal is settled first, which needs
 * the vault grant the knowledge base's vector store key is held under; until
 * then the run is refused and the REST layer answers 409.
 *
 * <p>
 * Also refused so: a run of a personal knowledge base while the token that
 * links what it may owe to the owner cannot be derived.
 */
public class SourceCleanupPendingException extends RuntimeException {

    public SourceCleanupPendingException(String message) {
        super(message);
    }
}
