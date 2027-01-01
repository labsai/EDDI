/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Registers a Discord integration's slash command in each of its allowed
 * guilds, one command at a time ({@link DiscordApiClient#upsertGuildCommand}).
 * <p>
 * The command is a chat-input command named {@code commandName} with one
 * required string option, {@value DiscordInteractionHandler#OPTION_MESSAGE}.
 * {@code integration_types} and {@code contexts} are not sent: Discord applies
 * them to global commands only, and a guild command is by nature a
 * guild-install command that cannot be used in DMs.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordCommandRegistrar {

    /** {@code CHAT_INPUT}. */
    static final int CHAT_INPUT = 1;

    /** {@code STRING}. */
    static final int OPTION_STRING = 3;

    static final int MAX_MESSAGE_LENGTH = 4000;

    /** What a registration did in one guild. */
    public record GuildResult(String guildId, int status, String commandId, String error) {
    }

    /** The result of a registration: the command and one result per guild. */
    public record CommandRegistration(String commandName, List<GuildResult> guilds) {
    }

    private final DiscordApiClient api;

    @Inject
    public DiscordCommandRegistrar(DiscordApiClient api) {
        this.api = api;
    }

    /** The command definition Discord receives. */
    static Map<String, Object> command(String commandName) {
        Map<String, Object> option = new LinkedHashMap<>();
        option.put("type", OPTION_STRING);
        option.put("name", DiscordInteractionHandler.OPTION_MESSAGE);
        option.put("description", "What to ask the agent");
        option.put("required", true);
        option.put("max_length", MAX_MESSAGE_LENGTH);
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("name", commandName);
        command.put("type", CHAT_INPUT);
        command.put("description", "Ask the agent connected to this channel");
        command.put("options", List.of(option));
        return command;
    }

    /**
     * Registers the integration's command in every allowed guild, in id order. A
     * guild that fails does not stop the others; a delivery failure (an open
     * breaker, a long rate limit) is reported for that guild.
     */
    public List<GuildResult> register(ChannelIntegrationConfiguration integration) {
        Map<String, String> pc = integration.getPlatformConfig();
        String applicationId = pc == null ? null : pc.get(DiscordChannelType.KEY_APPLICATION_ID);
        if (!DiscordChannelType.isSnowflake(applicationId)) {
            throw new IllegalArgumentException("The integration has no valid platformConfig.applicationId.");
        }
        Map<String, Object> command = command(DiscordChannelType.commandName(pc));
        List<GuildResult> results = new ArrayList<>();
        for (String guildId : new TreeSet<>(DiscordChannelType.allowedGuilds(pc))) {
            try {
                DiscordResponse response = api.upsertGuildCommand(integration, applicationId, guildId, command);
                String commandId = response.ok() ? response.body().path("id").asText(null) : null;
                String error = response.ok() ? null : describe(response);
                results.add(new GuildResult(guildId, response.status(), commandId, error));
            } catch (DiscordDeliveryException e) {
                results.add(new GuildResult(guildId, 0, null, e.getMessage()));
            }
        }
        return results;
    }

    private static String describe(DiscordResponse response) {
        if (response.status() == 403 || response.errorCode() == 50001) {
            return "Missing access: install the app in this server with the applications.commands scope.";
        }
        if (response.errorCode() == 30034) {
            return "Discord's daily limit of 200 command creates for this server is reached; retry tomorrow.";
        }
        String message = response.body().path("message").asText("");
        return "Discord answered HTTP " + response.status() + (message.isBlank() ? "" : ": " + truncate(message));
    }

    private static String truncate(String text) {
        return text.length() > 200 ? text.substring(0, 200) + "…" : text;
    }
}
