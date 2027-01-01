/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupEmailGateLostException;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;

import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Prepares a just-loaded {@link GroupConversation} for resume by checking its
 * {@code schemaVersion} against
 * {@link GroupConversation#CURRENT_SCHEMA_VERSION} (Wave 0, F6). A paused
 * discussion ({@code AWAITING_APPROVAL}) can sit in storage for days — long
 * enough for a deploy to land in between, changing the shape resume-time logic
 * depends on.
 *
 * @author ginccc
 */
public final class GroupConversationSchemaMigrations {

    private GroupConversationSchemaMigrations() {
    }

    /**
     * Migration functions, keyed by the version they upgrade <em>from</em> (so
     * entry {@code N} takes a version-{@code N} document to version {@code N+1}).
     * Almost every bump so far was additive — the new fields default correctly via
     * Jackson, so those hops ride the identity fallback below rather than a
     * registered entry. The one entry is {@link #gateMailCadence}. Every future
     * Wave item that adds a resume-relevant field bumps
     * {@link GroupConversation#CURRENT_SCHEMA_VERSION} and registers an entry here
     * only when the hop actually needs a transformation. Documents stored without a
     * {@code schemaVersion} key deserialize claiming
     * {@link GroupConversation#LEGACY_SCHEMA_VERSION} and enter the ladder at the
     * bottom.
     */
    private static final Map<Integer, UnaryOperator<GroupConversation>> MIGRATIONS = Map.of(10, GroupConversationSchemaMigrations::gateMailCadence);

    /**
     * A team cadence's discussion that a mail started, stored before discussions
     * carried the email approval gate: its later turns would run every tool call
     * ungated, so it gets the fail-closed gate. A discussion a mail started any
     * other way (a GROUP target, a delegation) has no gate by design and gets none.
     * On the 10→11 hop: 11 is the version that brought the gate. Some builds from
     * main know the gate and still stored an ungated discussion at 10, on purpose
     * or not; the two look the same, so both are gated.
     */
    private static GroupConversation gateMailCadence(GroupConversation gc) {
        if (gc.isRequiresGroupLease() && TurnOrigin.EMAIL.equals(gc.getOrigin()) && gc.getEmailApprovalGate() == null) {
            gc.setEmailApprovalGate(EmailApprovalGate.failClosedCarried());
        }
        return gc;
    }

    /**
     * @throws GroupDiscussionException
     *             if {@code gc}'s {@code schemaVersion} is newer than
     *             {@link GroupConversation#CURRENT_SCHEMA_VERSION} — this
     *             deployment predates the document and must not guess at a shape it
     *             does not understand; a {@link GroupEmailGateLostException} if an
     *             older version dropped its email approval gate
     */
    public static GroupConversation prepareForResume(GroupConversation gc) throws GroupDiscussionException {
        if (gc.getSchemaVersion() > GroupConversation.CURRENT_SCHEMA_VERSION) {
            throw new GroupDiscussionException(
                    "Cannot resume group conversation %s: document written by a newer version (schema %d, this deployment understands up to %d)"
                            .formatted(gc.getId(), gc.getSchemaVersion(), GroupConversation.CURRENT_SCHEMA_VERSION));
        }
        if (gc.hasLostEmailGate()) {
            throw new GroupEmailGateLostException();
        }
        // Up to what this document needs, not always to the newest version. Asked again
        // after each hop: one that adds the gate raises it.
        int stored = gc.getSchemaVersion();
        for (int v = stored; v < Math.max(stored, gc.requiredSchemaVersion()); v++) {
            gc = MIGRATIONS.getOrDefault(v, UnaryOperator.identity()).apply(gc);
        }
        gc.setSchemaVersion(Math.max(stored, gc.requiredSchemaVersion()));
        return gc;
    }
}
