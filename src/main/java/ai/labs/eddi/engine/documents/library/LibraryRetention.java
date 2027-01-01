/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.documents.DocumentBounds;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * How long a personal-library document is kept (WP-5a.4).
 * <p>
 * A document expires {@code retentionDays} after it was last opened. Without a
 * retention of its own it has the deployment's
 * ({@value #RETENTION_DAYS_PROPERTY}, 365). An agent designer may set
 * {@code documents.library.retentionDays}, which can only <b>shorten</b> it: a
 * value at or above the deployment's keeps the deployment's (the document then
 * stores none, and follows the deployment's value if an operator changes it).
 * {@code 0} means "keep until removed" and is the one value that lengthens
 * retention, so it is allowed only when the operator sets
 * {@value #ALLOW_UNLIMITED_PROPERTY}{@code =true}: refused when an agent is
 * saved otherwise, and ignored (the deployment's retention applies) when a
 * stored agent carries it.
 * <p>
 * A soft-removed document is purged {@value #REMOVAL_GRACE_DAYS_PROPERTY} days
 * after its removal, whatever its retention. The {@link DocumentLibraryReaper}
 * does both.
 *
 * @since 6.8.0
 */
public final class LibraryRetention {

    /** The deployment's retention, in days after the last opening. */
    public static final String RETENTION_DAYS_PROPERTY = "eddi.documents.library.retention-days";
    /**
     * The bound on {@code documents.library.retentionDays}: a higher designer value
     * is refused at save and clamped at deploy.
     */
    public static final String MAX_RETENTION_DAYS_PROPERTY = DocumentBounds.MAX_RETENTION_DAYS_PROPERTY;
    /** Built-in {@link #MAX_RETENTION_DAYS_PROPERTY}. */
    public static final int DEFAULT_MAX_RETENTION_DAYS = 730;
    /**
     * Whether a designer may keep documents until they are removed
     * ({@code retentionDays: 0}).
     */
    public static final String ALLOW_UNLIMITED_PROPERTY = "eddi.documents.library.retention.allow-unlimited";
    /** Days a soft-removed document stays restorable before it is purged. */
    public static final String REMOVAL_GRACE_DAYS_PROPERTY = "eddi.documents.library.removal-grace-days";
    /** Built-in {@link #REMOVAL_GRACE_DAYS_PROPERTY}. */
    public static final int DEFAULT_REMOVAL_GRACE_DAYS = 30;

    private LibraryRetention() {
    }

    /**
     * {@value #ALLOW_UNLIMITED_PROPERTY}, read from the deployment's configuration
     * on every call; anything but {@code true} (and a configuration that cannot be
     * read) is {@code false}.
     */
    public static boolean unlimitedAllowed() {
        try {
            return ConfigProvider.getConfig().getOptionalValue(ALLOW_UNLIMITED_PROPERTY, String.class)
                    .map(value -> "true".equalsIgnoreCase(value.strip())).orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * {@value #REMOVAL_GRACE_DAYS_PROPERTY}, read on every call; a value that is
     * not a number, or is negative, is the default. {@code 0} purges a removed
     * document at the next pass.
     */
    public static int removalGraceDays() {
        try {
            return ConfigProvider.getConfig().getOptionalValue(REMOVAL_GRACE_DAYS_PROPERTY, Integer.class).filter(days -> days >= 0)
                    .orElse(DEFAULT_REMOVAL_GRACE_DAYS);
        } catch (RuntimeException e) {
            return DEFAULT_REMOVAL_GRACE_DAYS;
        }
    }

    /**
     * The retention to store on a document an agent saves.
     *
     * @param designerDays
     *            the agent's resolved {@code library.retentionDays}; {@code null}
     *            when it sets none
     * @param deploymentDays
     *            {@value #RETENTION_DAYS_PROPERTY}; {@code 0} or less keeps
     *            documents without a retention of their own
     * @param allowUnlimited
     *            {@value #ALLOW_UNLIMITED_PROPERTY}
     * @return the document's own retention, or {@code null} for the deployment's: a
     *         positive designer value only when it is shorter than the deployment's
     *         (any positive value when that is unlimited), {@code 0} only when
     *         unlimited retention is allowed
     */
    public static Integer forDocument(Integer designerDays, int deploymentDays, boolean allowUnlimited) {
        if (designerDays == null || designerDays < 0) {
            return null;
        }
        if (designerDays == 0) {
            return allowUnlimited ? 0 : null;
        }
        if (deploymentDays <= 0) {
            return designerDays;
        }
        return designerDays < deploymentDays ? designerDays : null;
    }
}
