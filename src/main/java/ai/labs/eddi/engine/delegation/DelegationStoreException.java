/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

/** The {@link IDelegationAllowanceStore} could not answer. */
public class DelegationStoreException extends RuntimeException {

    public DelegationStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
