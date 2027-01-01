/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTypeRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Decides whether a Discord binding's public key may verify interactions.
 * <p>
 * The key is what ties a signed interaction, and the user identity inside it,
 * to the application. {@link DiscordApplicationProof} establishes on save that
 * the key is the application's own, but an import or a direct store write skips
 * the save, so a binding can carry a key nobody proved. Intake therefore counts
 * a binding's key only while its proof holds (see
 * {@link ChannelConnectionCredentials#applicationProven}); a binding that was
 * never proven answers nothing until an administrator saves it.
 */
@ApplicationScoped
public class DiscordKeyProofGate {

    private final ChannelConnectionCredentials credentials;
    private final ChannelTypeRegistry channelTypes;

    @Inject
    public DiscordKeyProofGate(ChannelConnectionCredentials credentials, ChannelTypeRegistry channelTypes) {
        this.credentials = credentials;
        this.channelTypes = channelTypes;
    }

    /**
     * Whether {@code integration}'s public key is proven to be its application's.
     */
    public boolean keyProven(ChannelIntegrationConfiguration integration) {
        return channelTypes.find(DiscordChannelType.ID).map(descriptor -> credentials.applicationProven(descriptor, integration))
                .orElse(false);
    }
}
