/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord.rest;

import ai.labs.eddi.configs.channels.IRestChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.integrations.discord.DiscordChannelType;
import ai.labs.eddi.integrations.discord.DiscordCommandRegistrar;
import ai.labs.eddi.integrations.discord.DiscordCommandRegistrar.CommandRegistration;
import ai.labs.eddi.integrations.discord.DiscordCommandRegistrar.GuildResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;

import java.util.List;

/**
 * {@link IRestDiscordCommands}: edit access to the integration first, then one
 * upsert per allowed guild through {@link DiscordCommandRegistrar}.
 *
 * @since 6.7.0
 */
@ApplicationScoped
@OrgBound
public class RestDiscordCommands implements IRestDiscordCommands {

    private final IRestChannelIntegrationStore channels;
    private final ResourceAccessGuard accessGuard;
    private final DiscordCommandRegistrar registrar;

    @Inject
    public RestDiscordCommands(IRestChannelIntegrationStore channels, ResourceAccessGuard accessGuard, DiscordCommandRegistrar registrar) {
        this.channels = channels;
        this.accessGuard = accessGuard;
        this.registrar = registrar;
    }

    @Override
    public CommandRegistration registerCommands(String id, Integer expectedVersion) {
        if (id == null || id.isBlank()) {
            throw new BadRequestException("An integration id is required.");
        }
        // Registering acts with the integration's bot token on its servers: the
        // same access an update of the integration needs.
        accessGuard.requireAccess(id, AccessLevel.EDIT, "channel integration");
        int version;
        try {
            version = channels.getCurrentResourceId(id).getVersion();
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("Channel integration " + id + " not found.");
        }
        // Checked against the version read here, and that same version is registered
        // below: a save after this point cannot change what is registered.
        if (expectedVersion != null && expectedVersion != version) {
            throw new ClientErrorException("Version " + expectedVersion + " is not the current version of channel integration " + id
                    + " (" + version + "); open the current version to register it.", Response.Status.CONFLICT);
        }
        ChannelIntegrationConfiguration integration = channels.readChannel(id, version);
        if (integration == null || integration.getChannelType() == null || !DiscordChannelType.ID.equalsIgnoreCase(integration.getChannelType())) {
            throw new BadRequestException("Channel integration " + id + " is not a Discord integration.");
        }
        List<GuildResult> results;
        try {
            results = registrar.register(integration);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage());
        }
        return new CommandRegistration(DiscordChannelType.commandName(integration.getPlatformConfig()), results);
    }
}
