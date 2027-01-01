/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import java.util.concurrent.Callable;

/**
 * Test support for code shaped by the marker state and the org mode
 * ({@link OrgLayout}, {@link OrgContext#mode()}). Both are static, so every
 * helper restores what it changed: a state left behind would leak into the next
 * test class of the same fork.
 */
public final class OrgTestLayout {

    private OrgTestLayout() {
    }

    /**
     * Runs {@code work} as if the startup check had read a marker in {@code state}.
     */
    public static <T> T withMarker(OrgMarkerState state, Callable<T> work) throws Exception {
        var previous = OrgLayout.published();
        OrgLayout.publish(state);
        try {
            return work.call();
        } finally {
            previous.ifPresentOrElse(OrgLayout::publish, OrgLayout::reset);
        }
    }

    /**
     * Runs {@code work} in {@link OrgMode#MULTI}, where any org can be bound and
     * the predicates are strict.
     */
    public static <T> T inMultiMode(Callable<T> work) throws Exception {
        OrgContext.configure(OrgMode.MULTI, OrgContextObserver.NONE);
        try {
            return work.call();
        } finally {
            OrgContext.configure(OrgMode.SINGLE, OrgContextObserver.NONE);
        }
    }
}
