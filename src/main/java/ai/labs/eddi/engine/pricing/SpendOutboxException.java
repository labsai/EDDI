/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

/** The spend outbox's database could not answer. */
public class SpendOutboxException extends RuntimeException {

    public SpendOutboxException(String message, Throwable cause) {
        super(message, cause);
    }
}
