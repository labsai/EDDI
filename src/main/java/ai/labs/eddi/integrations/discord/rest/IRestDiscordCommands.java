/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord.rest;

import ai.labs.eddi.integrations.discord.DiscordCommandRegistrar.CommandRegistration;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Slash-command registration for a Discord channel integration.
 *
 * @since 6.7.0
 */
@Path("/channelstore/discord")
@Tag(name = "Integrations / Discord", description = "Discord slash-command registration")
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestDiscordCommands {

    /**
     * Creates or updates the integration's slash command ({@code commandName},
     * default {@code eddi}) in each of its {@code allowedGuildIds}, one command at
     * a time, never replacing a guild's other commands. Needs edit access to the
     * integration. It registers the current version; with {@code version}, only
     * when that is still the current one (409 otherwise), so a page showing an
     * older version cannot register a newer one saved meanwhile.
     *
     * @return the command name and one result per guild ({@code guildId},
     *         {@code status}, {@code commandId}, {@code error})
     */
    @POST
    @Path("/{id}/commands")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Register the Discord integration's slash command in each allowed server (one command per call to "
            + "Discord, never the replace-all PUT).")
    CommandRegistration registerCommands(@PathParam("id") String id,
                                         @Parameter(description = "The version the caller shows; refused with 409 when it is not the "
                                                 + "current one")
                                         @QueryParam("version") Integer version);
}
