/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import java.util.function.Supplier;

/**
 * An embedding provider could not be reached, as opposed to refusing what it
 * was asked. As with {@link VectorStoreUnreachableException}, the message is
 * the client's and for the log only.
 *
 * @since 6.8.0
 */
public class EmbeddingProviderUnreachableException extends RuntimeException {

    private EmbeddingProviderUnreachableException(RuntimeException cause) {
        super(cause.getMessage(), cause);
    }

    /**
     * Runs a call to an embedding model. A failure to connect is thrown as this
     * exception; every other failure as it is.
     */
    static <T> T during(Supplier<T> modelCall) {
        try {
            return modelCall.get();
        } catch (RuntimeException e) {
            throw ConnectionFailure.isOne(e) ? new EmbeddingProviderUnreachableException(e) : e;
        }
    }
}
