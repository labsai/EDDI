/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.builder;

/**
 * A request that {@link BoundedJdkHttpClient}'s destination check stopped
 * before anything was sent: the provider never saw it, so it cannot have been
 * billed.
 */
public final class RequestNotSentException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    RequestNotSentException(IllegalArgumentException refusal) {
        super(refusal.getMessage(), refusal);
    }
}
