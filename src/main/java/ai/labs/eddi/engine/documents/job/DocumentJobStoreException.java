/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

/**
 * The document job store could not answer. A request is refused, a sweep pass
 * ends early and is retried on the next fire, an erasure step is reported
 * incomplete.
 *
 * @since 6.8.0
 */
public class DocumentJobStoreException extends RuntimeException {

    public DocumentJobStoreException(String message, Throwable cause) {
        super(message, cause);
    }

    public DocumentJobStoreException(String message) {
        super(message);
    }
}
