/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.integrations.channels.ChannelApplicationProof;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.Call;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The save-time proof that a Discord integration's connection holds its
 * application's bot token, and that its channel is one the integration may
 * serve. Two calls with the connection's token:
 * <ol>
 * <li>{@code GET /applications/@me} — the application the token belongs to. Its
 * {@code id} must be {@code applicationId} and its {@code verify_key}
 * {@code publicKey}. So every integration of one application carries the same,
 * real key, and nobody can declare another's application: a key of their own
 * would not match, and Discord's would not let them sign.</li>
 * <li>{@code GET /channels/{channelId}} — the channel must be visible to the
 * bot, a text channel (type 0), and in one of {@code allowedGuildIds}.</li>
 * </ol>
 * A failure to reach Discord refuses the save: an unproven application must not
 * be stored, because its key would decide how the application's endpoint
 * answers.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordApplicationProof implements ChannelApplicationProof {

    /** {@code GUILD_TEXT}. */
    static final int GUILD_TEXT = 0;

    private final DiscordRestTransport transport;

    @Inject
    public DiscordApplicationProof(DiscordRestTransport transport) {
        this.transport = transport;
    }

    @Override
    public String channelType() {
        return DiscordChannelType.ID;
    }

    @Override
    public List<String> prove(Map<String, String> platformConfig, Function<URI, ResolvedCredential> credential) {
        String applicationId = platformConfig.get(DiscordChannelType.KEY_APPLICATION_ID);
        String publicKey = DiscordChannelType.publicKey(platformConfig);
        String channelId = platformConfig.get(DiscordChannelType.KEY_CHANNEL_ID);
        // Keyed by the connection, not the claimed application: someone else's failed
        // saves for this application id must not pause its owner's.
        String breakerKey = "proof:" + platformConfig.get(DiscordChannelType.KEY_CONNECTION);
        DiscordResponse application;
        try {
            application = transport.send(new Call("get_application", breakerKey, null, "GET", "/applications/@me", null), credential);
        } catch (DiscordDeliveryException e) {
            return List.of("Discord could not be reached to verify the bot token (" + e.getMessage() + "). Please retry.");
        }
        if (application.status() == 401) {
            return List.of("platformConfig.connection: Discord refused the bot token. The connection must send "
                    + "'Authorization: Bot <token>' with the application's bot token.");
        }
        if (!application.ok()) {
            return List.of("Discord answered HTTP " + application.status() + " when asked for the bot's application.");
        }
        String actualId = application.body().path("id").asText("");
        String actualKey = application.body().path("verify_key").asText("");
        if (!actualId.equals(applicationId)) {
            return List.of("platformConfig.connection holds the bot token of another Discord application, not of application "
                    + applicationId + ".");
        }
        if (publicKey == null || !actualKey.equalsIgnoreCase(publicKey)) {
            return List.of("platformConfig.publicKey is not application " + applicationId + "'s public key: copy it from the "
                    + "Developer Portal, General Information.");
        }
        DiscordResponse channel;
        try {
            channel = transport.send(new Call("get_channel", breakerKey, null, "GET", "/channels/" + channelId, null), credential);
        } catch (DiscordDeliveryException e) {
            return List.of("Discord could not be reached to check platformConfig.channelId (" + e.getMessage() + "). Please retry.");
        }
        if (channel.status() == 403 || channel.status() == 404) {
            return List.of("platformConfig.channelId: the bot cannot see channel " + channelId + ". Install the app in the server "
                    + "with the bot and applications.commands scopes, and give it View Channel there.");
        }
        if (!channel.ok()) {
            return List.of("Discord answered HTTP " + channel.status() + " when asked for channel " + channelId + ".");
        }
        String guildId = channel.body().path("guild_id").asText("");
        if (!DiscordChannelType.allowedGuilds(platformConfig).contains(guildId)) {
            return List.of("platformConfig.channelId: channel " + channelId + " is not in one of platformConfig.allowedGuildIds.");
        }
        if (channel.body().path("type").asInt(-1) != GUILD_TEXT) {
            return List.of("platformConfig.channelId: channel " + channelId + " is not a text channel. Discord D1 answers in text "
                    + "channels only; forum, media, announcement and voice channels are not supported.");
        }
        return List.of();
    }
}
