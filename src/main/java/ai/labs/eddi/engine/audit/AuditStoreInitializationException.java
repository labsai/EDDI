/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

/**
 * The audit store could not prepare itself (create or upgrade its schema).
 * <p>
 * That is a statement about the store, never about the entry being written: the
 * ledger treats it as an outage whatever SQLState the cause carries. A schema
 * step that loses a catalog race reports a unique violation (23505) and the
 * schema back-off replays that state for every call within its window, so
 * reading it as "this entry is already stored" or "this entry's content was
 * refused" would drop or dead-letter every entry of the batch for a failure
 * that has nothing to do with them. {@link AuditStoreFailures} stops at this
 * type without classifying the cause.
 */
public class AuditStoreInitializationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AuditStoreInitializationException(String message, Throwable cause) {
        super(message, cause);
    }
}
