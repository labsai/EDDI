/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import java.util.function.Supplier;

/**
 * A vector store could not be reached, as opposed to refusing what it was
 * asked. The message is the driver's, for the log only: it can name a host. A
 * caller that tells a user or a model says no more than that the store was not
 * reachable.
 *
 * @since 6.8.0
 */
public class VectorStoreUnreachableException extends RuntimeException {

    private VectorStoreUnreachableException(RuntimeException cause) {
        super(cause.getMessage(), cause);
    }

    /**
     * Runs a call to a vector store. A failure to connect is thrown as this
     * exception; every other failure as it is.
     */
    static <T> T during(Supplier<T> storeCall) {
        try {
            return storeCall.get();
        } catch (RuntimeException e) {
            throw ConnectionFailure.isOne(e) ? new VectorStoreUnreachableException(e) : e;
        }
    }
}
