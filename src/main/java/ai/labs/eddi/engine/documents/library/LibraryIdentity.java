/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.engine.security.spaces.Subjects;

import java.util.Optional;

/**
 * Who a personal library belongs to — the one place that decides it (I2).
 * <p>
 * A library is reachable only for a <b>verified</b> user: the conversation's
 * {@code ResolutionPrincipal} provenance must be {@link Provenance#VERIFIED}
 * and its user id non-blank. A self-asserted id — a caller-supplied header
 * behind one shared {@code /v1} key, an anonymous session, a conversation older
 * than provenance — never opens anyone's library, unless the operator opts in
 * with {@value #ALLOW_SELF_ASSERTED} (default {@code false}) for a trusted
 * single-tenant gateway. A blank user id never does, whatever the setting.
 * <p>
 * The owner key is
 * {@code SpaceTenants.tenantFor(Subjects.personalSpace(userId))} — the key the
 * store files the user's library documents under, and the key erasure (WP-5a.4)
 * and REST (WP-5a.5) must compute the same way: they call {@link #ownerKeyOf}.
 *
 * @since 6.8.0
 */
public final class LibraryIdentity {

    /** Operator opt-in that lets a self-asserted user id have a library. */
    public static final String ALLOW_SELF_ASSERTED = "eddi.documents.library.allow-self-asserted";

    private LibraryIdentity() {
    }

    /**
     * A user who may have a library, with the key the library is stored under.
     *
     * @param userId
     *            the conversation's user id, as it is
     * @param ownerKey
     *            {@link #ownerKeyOf(String)} of it
     */
    public record LibraryUser(String userId, String ownerKey) {

        /** The store's owner of this user's personal library. */
        public OwnerRef owner() {
            return new OwnerRef(OwnerScope.USER, ownerKey, userId);
        }
    }

    /**
     * The conversation's user, when that user may have a library: verified, or
     * self-asserted with {@code allowSelfAsserted}; never without a user id.
     */
    public static Optional<LibraryUser> verifiedUser(IConversationMemory memory, boolean allowSelfAsserted) {
        // An A2A peer is no verified user, whatever id it authenticated with: its
        // conversations get no library (a2a-protocol.md, File parts).
        if (memory == null || memory.isA2aPeer()) {
            return Optional.empty();
        }
        return of(memory.getUserId(), memory.getResolutionProvenance(), allowSelfAsserted);
    }

    /**
     * As {@link #verifiedUser(IConversationMemory, boolean)}, from the parts — for
     * callers that hold no memory (REST acts for the authenticated principal, which
     * is verified by construction).
     *
     * @param provenance
     *            {@code null} counts as not verified
     */
    public static Optional<LibraryUser> of(String userId, Provenance provenance, boolean allowSelfAsserted) {
        if (userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        if (provenance != Provenance.VERIFIED && !allowSelfAsserted) {
            return Optional.empty();
        }
        String ownerKey = ownerKeyOf(userId);
        return ownerKey == null ? Optional.empty() : Optional.of(new LibraryUser(userId, ownerKey));
    }

    /**
     * The owner key of a user's personal library, or {@code null} for a blank or
     * unusable user id.
     */
    public static String ownerKeyOf(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        // Exactly as SpaceResourcesGdprParticipant derives it: Subjects trims the id
        // itself.
        String space = Subjects.personalSpace(userId);
        if (space == null) {
            return null;
        }
        try {
            return SpaceTenants.tenantFor(space);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
