/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;

/**
 * Who may do what with a library document (D§12.2) — the one place that decides
 * it, for every path that reaches a team library.
 * <p>
 * Attachments have no descriptors, so {@code ResourceAccessGuard} does not
 * apply; this check evaluates the same {@link AccessLevel}s from a caller's
 * spaces. It is a pure function: the caller supplies who is asking, and nothing
 * here reads a security context, a store or the user directory.
 *
 * <table>
 * <caption>Levels of a {@link OwnerScope#TEAM} document</caption>
 * <tr>
 * <th>Caller</th>
 * <th>Level</th>
 * </tr>
 * <tr>
 * <td>not verified (self-asserted, no provenance, anonymous)</td>
 * <td>none — whatever else is true</td>
 * </tr>
 * <tr>
 * <td>verified administrator</td>
 * <td>{@code OWN}</td>
 * </tr>
 * <tr>
 * <td>verified member who contributed it</td>
 * <td>{@code OWN} (remove, move)</td>
 * </tr>
 * <tr>
 * <td>verified member</td>
 * <td>{@code EDIT}: list, open, read, download; adding needs the member's own
 * confirmation on top (WP-5b.2), which this level does not stand for</td>
 * </tr>
 * <tr>
 * <td>anyone else, a contributor who left the team included</td>
 * <td>none</td>
 * </tr>
 * </table>
 * <p>
 * <b>Membership</b> is the current token's team subjects
 * ({@link CallerSpaces#teamSubjectsOf}) — on a request thread from
 * {@code ResourceAccessGuard.callerSpaces()}, inside a turn from
 * {@code CallerIdentityContext.current().teamSubjects()}. Never the user
 * directory's last-seen memberships. An empty list means "in no team": fail
 * closed.
 * <p>
 * A {@link OwnerScope#USER} document has exactly one reader: its owner,
 * verified ({@code OWN}). An administrator gets nothing on another user's
 * personal library — the override is for team documents only. A
 * conversation-owned file is no library document: no level.
 * <p>
 * <b>Admin:</b> pass {@code true} only when authorization is enforced. With
 * authorization off every caller counts as an administrator; such a caller is
 * also never {@link Provenance#VERIFIED}, which is why provenance is checked
 * first.
 *
 * @since 6.8.0
 */
public final class LibraryAccessCheck {

    private LibraryAccessCheck() {
    }

    /**
     * What {@code caller} may do with {@code doc}.
     *
     * @param caller
     *            the caller's spaces; {@code null} counts as anonymous
     * @param provenance
     *            how the caller's identity was established; anything but
     *            {@link Provenance#VERIFIED} gets no level
     * @param admin
     *            whether the caller holds the administrator role, with
     *            authorization enforced
     * @return the level, or {@code null} for none
     */
    public static AccessLevel levelFor(CallerSpaces caller, Provenance provenance, boolean admin, LibraryEntry doc) {
        if (doc == null || doc.scope() == null || doc.ownerKey() == null || provenance != Provenance.VERIFIED) {
            return null;
        }
        if (caller == null || caller.isAnonymous()) {
            return null;
        }
        return switch (doc.scope()) {
            case CONVERSATION -> null;
            case USER -> ownsPersonal(caller, doc.ownerKey()) ? AccessLevel.OWN : null;
            case TEAM -> teamLevel(caller, admin, doc);
        };
    }

    private static AccessLevel teamLevel(CallerSpaces caller, boolean admin, LibraryEntry doc) {
        AccessLevel library = teamLibraryLevel(caller, admin, doc.ownerKey());
        if (library == AccessLevel.EDIT && caller.isSelf(doc.contributedBy())) {
            return AccessLevel.OWN;
        }
        return library;
    }

    /**
     * What {@code caller} may do with a team library as a whole — list it, and
     * (with the confirmation of WP-5b.2) add to it: {@code OWN} for a verified
     * administrator, {@code EDIT} for a verified member, else nothing. A document's
     * own level ({@link #levelFor}) can only be higher, for its contributor.
     *
     * @param teamOwnerKey
     *            the team library's owner key ({@code TeamSpace.ownerKey()})
     * @return the level, or {@code null} for none
     */
    public static AccessLevel levelForTeam(CallerSpaces caller, Provenance provenance, boolean admin, String teamOwnerKey) {
        if (teamOwnerKey == null || provenance != Provenance.VERIFIED || caller == null || caller.isAnonymous()) {
            return null;
        }
        return teamLibraryLevel(caller, admin, teamOwnerKey);
    }

    private static AccessLevel teamLibraryLevel(CallerSpaces caller, boolean admin, String teamOwnerKey) {
        if (admin) {
            return AccessLevel.OWN;
        }
        boolean member = TeamSpace.memberTeamFor(CallerSpaces.teamSubjectsOf(caller), teamOwnerKey).isPresent();
        return member ? AccessLevel.EDIT : null;
    }

    private static boolean ownsPersonal(CallerSpaces caller, String ownerKey) {
        for (String principal : caller.selfPrincipals()) {
            if (ownerKey.equals(LibraryIdentity.ownerKeyOf(principal))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code held} allows an action that needs {@code required}.
     */
    public static boolean allows(AccessLevel held, AccessLevel required) {
        return held != null && held.includes(required);
    }

    /**
     * Refuses an action {@code held} does not allow — as "not found", never as
     * "forbidden", so that the answer tells a caller nothing about documents they
     * may not see.
     *
     * @throws NotVisible
     *             when {@code held} is {@code null} or below {@code required}
     */
    public static void require(AccessLevel held, AccessLevel required) {
        if (!allows(held, required)) {
            throw new NotVisible();
        }
    }

    /**
     * A refusal that every surface answers like a missing document (REST: the one
     * 404 body).
     */
    public static final class NotVisible extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public NotVisible() {
            super("Not found", null, false, false);
        }
    }
}
