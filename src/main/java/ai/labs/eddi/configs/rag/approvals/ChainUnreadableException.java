/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

/**
 * Part of what an agent version runs could not be read, so nobody can say what
 * it does with a text.
 */
public class ChainUnreadableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ChainUnreadableException(String message, Throwable cause) {
        super(message, cause);
    }
}
