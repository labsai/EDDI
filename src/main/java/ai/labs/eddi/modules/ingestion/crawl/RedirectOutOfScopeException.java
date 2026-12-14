/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

/**
 * A redirect hop the crawl's scope refused before it was requested.
 *
 * <p>
 * Not a transport failure: the server answered, and its answer points outside
 * what the operator asked to crawl, as it will on the next run. The crawler
 * counts it as skipped - exactly as it does a redirect whose final URL lands
 * out of scope - so the page it used to be can be reconciled as missing,
 * instead of being marked unreachable and kept forever.
 */
public final class RedirectOutOfScopeException extends IllegalArgumentException {

    public RedirectOutOfScopeException(String message) {
        super(message);
    }

    /** Whether {@code error} or one of its causes is a scope refusal. */
    static boolean isScopeRefusal(Throwable error) {
        Throwable cause = error;
        // Bounded: a cause chain can be cyclic.
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof RedirectOutOfScopeException) {
                return true;
            }
        }
        return false;
    }
}
