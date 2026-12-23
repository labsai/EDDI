/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

/**
 * A team's {@code allowExternalShare} setting: whether files a team library
 * owns may leave the deployment at all ({@link EgressGate}).
 * <p>
 * Answered by the team-library settings ({@code TeamLibrarySettingsService}):
 * the operator's {@code eddi.documents.team-library.allow-external-share}
 * <b>and</b> the team's own setting, both {@code false} by default. Without a
 * bean implementing this interface {@link EgressGate} finds none and refuses
 * every {@link OwnerScope#TEAM}-owned file.
 *
 * @since 6.8.0
 */
public interface TeamExternalShare {

    /**
     * @param teamOwnerKey
     *            the owner key of a {@link OwnerScope#TEAM}-owned root (the team
     *            space's tenant id)
     * @return whether the team allows its files to be sent out of the deployment;
     *         {@code false} for a team this deployment does not know
     */
    boolean allowsExternalShare(String teamOwnerKey);
}
