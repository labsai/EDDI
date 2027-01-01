/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

/**
 * A team's own settings, as the code that enforces limits needs them: the
 * attachment stores (a team library's quota) and the document-job sweeper (how
 * many of a team's jobs run at once).
 * <p>
 * Team settings only <b>tighten</b> the operator's values (plan I6): every
 * method receives the operator's value and returns it or something stricter,
 * never something looser. Without a bean implementing this interface the
 * operator's values apply unchanged.
 *
 * @since 6.8.0
 */
public interface TeamLibraryPolicy {

    /**
     * A team library's limits.
     *
     * @param teamOwnerKey
     *            the owner key of the team library (the team space's tenant id)
     * @param operator
     *            the operator's per-team limits
     * @return {@code operator}, or limits no looser than it
     */
    LibraryStoreSupport.Limits libraryLimits(String teamOwnerKey, LibraryStoreSupport.Limits operator);

    /**
     * How many background jobs of a team library may run at once.
     *
     * @param teamOwnerKey
     *            the owner key of the team library
     * @param operatorMax
     *            {@code eddi.documents.processing.max-concurrent-per-team}
     * @return {@code operatorMax}, or less
     */
    int maxConcurrentJobs(String teamOwnerKey, int operatorMax);
}
