/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.Call;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * The Discord REST calls of one integration: interaction follow-ups (the
 * interaction token authenticates them, for 15 minutes) and bot-token calls
 * (the token comes from the integration's connection, resolved per call by
 * {@link ChannelConnectionCredentials}, and only ever sent to
 * {@code https://discord.com}).
 * <p>
 * Every message this client creates or edits carries {@code allowed_mentions:
 * {"parse": []}}: agent output is untrusted text, and an {@code @everyone} or a
 * role mention in it must not ping a server.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordApiClient {

    /** {@code allowed_mentions} that parse nothing. */
    static final Map<String, Object> NO_MENTIONS = Map.of("parse", List.of());

    /** The {@code EPHEMERAL} message flag. */
    public static final int FLAG_EPHEMERAL = 64;

    /** Thread auto-archive after a day without activity. */
    static final int AUTO_ARCHIVE_MINUTES = 1440;

    private final DiscordRestTransport transport;
    private final ChannelConnectionCredentials credentials;

    @Inject
    public DiscordApiClient(DiscordRestTransport transport, ChannelConnectionCredentials credentials) {
        this.transport = transport;
        this.credentials = credentials;
    }

    // ─── Interaction webhook (token in the path, no bot token) ──────────────────

    /** The id of the interaction's original response message, if it can be read. */
    public Optional<String> originalMessageId(ChannelIntegrationConfiguration integration, InteractionRef ref) {
        DiscordResponse response = transport.send(webhookCall(integration, ref, "get_original", "GET", "/messages/@original", null), null);
        String id = response.ok() ? response.body().path("id").asText(null) : null;
        return DiscordChannelType.isSnowflake(id) ? Optional.of(id) : Optional.empty();
    }

    /** Replaces the original response's content. */
    public DiscordResponse editOriginal(ChannelIntegrationConfiguration integration, InteractionRef ref, String content) {
        return transport.send(webhookCall(integration, ref, "edit_original", "PATCH", "/messages/@original", messageBody(content, 0)),
                null);
    }

    /** Posts a follow-up message to the interaction. */
    public DiscordResponse followup(ChannelIntegrationConfiguration integration, InteractionRef ref, String content, boolean ephemeral) {
        return transport.send(webhookCall(integration, ref, "followup", "POST", "", messageBody(content, ephemeral ? FLAG_EPHEMERAL : 0)),
                null);
    }

    // ─── Bot token ─────────────────────────────────────────────────────────────

    /** {@code GET /applications/@me}: the application the bot token belongs to. */
    public DiscordResponse currentApplication(ChannelIntegrationConfiguration integration) {
        return transport.send(new Call("get_application", breakerKey(integration), null, "GET", "/applications/@me", null),
                botToken(integration));
    }

    /** Posts a message into a channel or thread. */
    public DiscordResponse createMessage(ChannelIntegrationConfiguration integration, String channelId, String content) {
        return createMessage(integration, channelId, messageBody(content, 0));
    }

    /**
     * Posts a prepared message body (an approval card with components) into a
     * channel or thread. The body must already carry {@code allowed_mentions}.
     */
    public DiscordResponse createMessage(ChannelIntegrationConfiguration integration, String channelId, Map<String, Object> body) {
        requireSnowflake(channelId);
        if (!body.containsKey("allowed_mentions")) {
            throw new IllegalArgumentException("A message body must say which mentions it parses");
        }
        return transport.send(new Call("create_message", breakerKey(integration), "channel:" + channelId + ":messages", "POST",
                "/channels/" + channelId + "/messages", body), botToken(integration));
    }

    /**
     * Starts a public thread from a message. A text channel's message makes a
     * public thread, an announcement channel's an announcement thread; forum and
     * media channels refuse.
     */
    public DiscordResponse startThreadFromMessage(ChannelIntegrationConfiguration integration, String channelId, String messageId,
                                                  String name) {
        requireSnowflake(channelId);
        requireSnowflake(messageId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", threadName(name));
        body.put("auto_archive_duration", AUTO_ARCHIVE_MINUTES);
        return transport.send(new Call("start_thread_from_message", breakerKey(integration), "channel:" + channelId + ":threads", "POST",
                "/channels/" + channelId + "/messages/" + messageId + "/threads", body), botToken(integration));
    }

    /** Unarchives a thread (needs MANAGE_THREADS unless the bot may send there). */
    public DiscordResponse unarchiveThread(ChannelIntegrationConfiguration integration, String threadId) {
        requireSnowflake(threadId);
        return transport.send(new Call("edit_channel", breakerKey(integration), "channel:" + threadId + ":edit", "PATCH",
                "/channels/" + threadId, Map.of("archived", false)), botToken(integration));
    }

    /**
     * Creates or updates one guild command: Discord's create endpoint is an upsert
     * by name ("will update the existing command"), so this never touches the
     * guild's other commands — unlike the bulk {@code PUT}, which replaces them
     * all. Creates count against 200 per guild per day.
     */
    public DiscordResponse upsertGuildCommand(ChannelIntegrationConfiguration integration, String applicationId, String guildId,
                                              Map<String, Object> command) {
        requireSnowflake(applicationId);
        requireSnowflake(guildId);
        return transport.send(new Call("upsert_command", breakerKey(integration), "commands:" + applicationId + ":" + guildId, "POST",
                "/applications/" + applicationId + "/guilds/" + guildId + "/commands", command), botToken(integration));
    }

    /**
     * A thread name from the user's text: one line, no mention syntax, at most 100
     * characters (Discord's limit), never empty.
     */
    static String threadName(String text) {
        String name = text == null ? "" : text.replaceAll("[\\r\\n\\t]+", " ").replace("@", "").replace("<", "").replace(">", "").trim();
        if (name.isEmpty()) {
            name = "EDDI";
        }
        if (name.length() > 100) {
            int cut = 99;
            if (Character.isHighSurrogate(name.charAt(cut - 1))) {
                cut--;
            }
            name = name.substring(0, cut) + "…";
        }
        return name;
    }

    static Map<String, Object> messageBody(String content, int flags) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("content", content == null ? "" : content);
        body.put("allowed_mentions", NO_MENTIONS);
        if (flags != 0) {
            body.put("flags", flags);
        }
        return body;
    }

    private Call webhookCall(ChannelIntegrationConfiguration integration, InteractionRef ref, String route, String method, String suffix,
                             Object body) {
        return new Call(route, breakerKey(integration), "webhook:" + ref.applicationId() + ":" + ref.interactionId(), method,
                "/webhooks/" + ref.applicationId() + "/" + ref.token() + suffix, body);
    }

    private Function<URI, ResolvedCredential> botToken(ChannelIntegrationConfiguration integration) {
        return uri -> {
            try {
                return credentials.resolve(integration, uri);
            } catch (ConnectionException e) {
                throw new DiscordDeliveryException("The bot token of integration '" + integration.getName() + "' could not be resolved: "
                        + e.getMessage(), e);
            }
        };
    }

    /**
     * The breaker key: the integration's channel, which one integration of the type
     * holds. Not its display name, which older data does not keep unique, so two
     * tenants' integrations could share one breaker.
     */
    static String breakerKey(ChannelIntegrationConfiguration integration) {
        String channel = integration == null || integration.getPlatformConfig() == null
                ? null
                : integration.getPlatformConfig().get(DiscordChannelType.KEY_CHANNEL_ID);
        return "channel:" + (channel == null ? "?" : channel);
    }

    private static void requireSnowflake(String id) {
        if (!DiscordChannelType.isSnowflake(id)) {
            throw new IllegalArgumentException("Not a Discord id");
        }
    }

    /**
     * What a follow-up needs from the interaction: the application, the interaction
     * id (for its rate-limit bucket) and its token. The token is a credential for
     * 15 minutes: never log it.
     */
    public record InteractionRef(String applicationId, String interactionId, String token) {
        public InteractionRef {
            if (!DiscordChannelType.isSnowflake(applicationId) || !DiscordChannelType.isSnowflake(interactionId) || token == null
                    || !token.matches("^[A-Za-z0-9._-]{1,500}$")) {
                throw new IllegalArgumentException("Not a usable interaction reference");
            }
        }

        @Override
        public String toString() {
            return "InteractionRef[applicationId=" + applicationId + ", interactionId=" + interactionId + ", token=<REDACTED>]";
        }
    }
}
