/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

import java.util.Locale;
import java.util.Optional;

/**
 * The operator's decisions on what happens to team documents when people and
 * teams go (WP-5b.3).
 *
 * @since 6.8.0
 */
public final class TeamLifecycleSettings {

    private static final Logger LOGGER = Logger.getLogger(TeamLifecycleSettings.class);

    /**
     * What erasing a person does with the documents they added to a team's library.
     * No default: {@link TeamLibraryStartupGuard} requires it with the team library
     * on.
     */
    public static final String ON_CONTRIBUTOR_ERASURE = "eddi.documents.team-library.on-contributor-erasure";
    /**
     * How long the documents of a team whose space no longer exists are kept.
     */
    public static final String ORPHAN_GRACE_DAYS = "eddi.documents.team-library.orphan-grace-days";
    public static final int DEFAULT_ORPHAN_GRACE_DAYS = 90;

    /** The two values of {@link #ON_CONTRIBUTOR_ERASURE}. */
    public enum ContributorErasure {
        /** The document stays with the team; the contributor is pseudonymized. */
        KEEP,
        /** Everything the person contributed is deleted. */
        DELETE;

        /** The value as configured; empty for anything else, unset included. */
        static Optional<ContributorErasure> parse(String value) {
            if (value == null) {
                return Optional.empty();
            }
            return switch (value.strip().toLowerCase(Locale.ROOT)) {
                case "keep" -> Optional.of(KEEP);
                case "delete" -> Optional.of(DELETE);
                default -> Optional.empty();
            };
        }
    }

    private TeamLifecycleSettings() {
    }

    /** What the operator decided; empty when unset or not one of the two values. */
    public static Optional<ContributorErasure> onContributorErasure(Config config) {
        return config.getOptionalValue(ON_CONTRIBUTOR_ERASURE, String.class).flatMap(ContributorErasure::parse);
    }

    /**
     * The grace period in days. Never less than one: a value that is not a positive
     * number reads as the default, so that a typo deletes nothing early.
     */
    public static int orphanGraceDays(Config config) {
        String value = config.getOptionalValue(ORPHAN_GRACE_DAYS, String.class).map(String::strip).orElse("");
        if (value.isEmpty()) {
            return DEFAULT_ORPHAN_GRACE_DAYS;
        }
        try {
            int days = Integer.parseInt(value);
            if (days > 0) {
                return days;
            }
        } catch (NumberFormatException e) {
            // Reported below.
        }
        LOGGER.warnf("%s is not a positive number of days; using %d", ORPHAN_GRACE_DAYS, DEFAULT_ORPHAN_GRACE_DAYS);
        return DEFAULT_ORPHAN_GRACE_DAYS;
    }
}
