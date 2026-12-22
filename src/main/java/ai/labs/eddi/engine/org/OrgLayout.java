/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import java.util.Objects;
import java.util.Optional;

/**
 * The marker state the store helpers ({@link OrgCollections}, {@link OrgSql})
 * shape their predicates and keys by (plan §5.2, §5.3).
 * <p>
 * Before the marker ({@link OrgMarkerState#ABSENT}) the helpers add no
 * predicate: only {@link OrgId#DEFAULT} can exist, and documents written before
 * Phase 1 carry no {@code orgId} until the enablement backfills them, so a
 * predicate would hide them. From {@link OrgMarkerState#SWITCHING} on the
 * predicates are strict.
 * <p>
 * <b>Not yet read.</b> {@link DataLayoutGuard} publishes the marker it read
 * before any other startup observer runs. Until then the state is unknown, and
 * the rule is:
 * <ul>
 * <li>in {@link OrgMode#MULTI} the predicates are always strict. No release can
 * start in multi mode yet: {@link OrgConfig} refuses it whatever the marker
 * says. Once the enablement ships it will need the marker to be
 * {@code ENABLED}, so strict is the only state it can legitimately run in, and
 * an unread marker fails closed;</li>
 * <li>in {@link OrgMode#SINGLE} an unread marker counts as {@code ABSENT}. Only
 * the default org can be bound there, so no predicate is needed for isolation,
 * and a strict one would hide every pre-Phase-1 document.</li>
 * </ul>
 * <b>Not polled yet.</b> The plan polls the marker every 10 s so that a running
 * node picks up {@code SWITCHING}. No binary can move the marker yet (the
 * enablement is Phase 3), so this class holds the state read at startup; the
 * poller comes with the enablement.
 */
public final class OrgLayout {

    /** {@code null} until {@link DataLayoutGuard} publishes the marker. */
    private static volatile OrgMarkerState published;

    private OrgLayout() {
    }

    /**
     * True when the store helpers must add the org predicate and use the
     * org-including unique keys.
     */
    public static boolean predicatesActive() {
        if (OrgContext.mode() == OrgMode.MULTI) {
            return true;
        }
        OrgMarkerState state = published;
        return state != null && state != OrgMarkerState.ABSENT;
    }

    /** The published marker state; empty until the startup check has run. */
    public static Optional<OrgMarkerState> published() {
        return Optional.ofNullable(published);
    }

    /** Called by {@link DataLayoutGuard} with the marker it read at startup. */
    static void publish(OrgMarkerState state) {
        published = Objects.requireNonNull(state, "state");
    }

    /** Test support: back to "not yet read". */
    static void reset() {
        published = null;
    }
}
