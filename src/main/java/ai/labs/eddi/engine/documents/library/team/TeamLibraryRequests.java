/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.library.LibraryAccessCheck;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Who is asking, for the team-library paths of a REST request — and the display
 * label of a contributor. Request threads only: the team subjects are read from
 * the request's token ({@code ResourceAccessGuard.callerSpaces()}).
 * <p>
 * <b>Every condition must hold, or there is no caller</b> (and the path answers
 * the one 404): the team library is enabled with workspaces enforced, which
 * needs authorization; the request carries a named principal. Such a caller is
 * {@link Provenance#VERIFIED} by construction: a self-asserted identity never
 * reaches a team path, whatever
 * {@code eddi.documents.library.allow-self-asserted} says. The administrator
 * flag is read only after authorization is known to be enforced — with
 * authorization off every caller would count as one.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamLibraryRequests {

    private final Supplier<Optional<TeamCaller>> caller;
    private final Function<String, String> contributorLabels;
    private final TeamLibrarySettingsService settings;

    @Inject
    public TeamLibraryRequests(ResourceAccessGuard access, ConversationAccessGuard conversations, TeamLibrarySettingsService settings,
            UserDirectory directory) {
        this(() -> currentCaller(access, conversations, settings), principal -> labelOf(directory, principal), settings);
    }

    /** For tests: explicit parts. */
    public TeamLibraryRequests(Supplier<Optional<TeamCaller>> caller, Function<String, String> contributorLabels,
            TeamLibrarySettingsService settings) {
        this.caller = caller;
        this.contributorLabels = contributorLabels;
        this.settings = settings;
    }

    private static Optional<TeamCaller> currentCaller(ResourceAccessGuard access, ConversationAccessGuard conversations,
                                                      TeamLibrarySettingsService settings) {
        if (!settings.enabled() || !conversations.authorizationEnabled()) {
            return Optional.empty();
        }
        CallerSpaces spaces = access.callerSpaces();
        if (spaces == null || spaces.isAnonymous()) {
            return Optional.empty();
        }
        return Optional.of(new TeamCaller(spaces, access.isAdmin()));
    }

    /** The caller of this request, when the team library is open to them at all. */
    public Optional<TeamCaller> current() {
        return caller.get();
    }

    /** The team library's switch and settings. */
    public TeamLibrarySettingsService settings() {
        return settings;
    }

    /**
     * How to show the contributor {@code userId}: their display name or user name
     * from the directory; {@code null} when the directory has none — never the user
     * id itself.
     */
    public String contributorLabel(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        try {
            String label = contributorLabels.apply(userId);
            return label == null || label.isBlank() || label.equals(userId) ? null : label;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String labelOf(UserDirectory directory, String principal) {
        if (directory == null) {
            return null;
        }
        DirectoryUser user = directory.lookup(List.of(principal)).get(principal);
        return user == null ? null : user.label();
    }

    /**
     * A verified caller of a team-library path.
     *
     * @param spaces
     *            the caller's spaces, from the request's token
     * @param admin
     *            whether they hold the administrator role (authorization is
     *            enforced here)
     */
    public record TeamCaller(CallerSpaces spaces, boolean admin) {

        /** Their level on one document. */
        public AccessLevel levelFor(LibraryEntry entry) {
            return LibraryAccessCheck.levelFor(spaces, Provenance.VERIFIED, admin, entry);
        }

        /** Their level on a team library as a whole. */
        public AccessLevel levelForTeam(TeamSpace team) {
            return LibraryAccessCheck.levelForTeam(spaces, Provenance.VERIFIED, admin, team.ownerKey());
        }

        /** Whether the token names them a member of {@code team}. */
        public boolean isMember(TeamSpace team) {
            return TeamSpace.memberTeamFor(CallerSpaces.teamSubjectsOf(spaces), team.ownerKey()).isPresent();
        }
    }
}
