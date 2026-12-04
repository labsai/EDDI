/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

/**
 * A team's {@code allowExternalShare} setting: whether files a team library
 * owns may leave the deployment at all ({@link EgressGate}).
 * <p>
 * The team-library settings that answer this land with the team library. Until
 * a bean implements this interface, {@link EgressGate} finds none and refuses
 * every {@link OwnerScope#TEAM}-owned file — the setting's default,
 * {@code false}.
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
