/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.integrations.channels.ChannelTypeDescriptor;
import jakarta.enterprise.context.ApplicationScoped;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Discord, over HTTP interactions (D1). Connection-backed: the integration
 * holds ids and options only, and the bot token lives in a {@code STATIC}
 * connection ({@code Authorization: Bot ${vault:…}}, {@code baseUrlAllowlist}
 * {@code https://discord.com}) named by {@code platformConfig.connection}.
 * <p>
 * Keys:
 * <ul>
 * <li>{@code applicationId} (required): the Discord application id, the last
 * segment of the interactions endpoint URL.</li>
 * <li>{@code publicKey} (required): the application's Ed25519 public key, 64
 * hex characters. Public, so it may be stored as written.</li>
 * <li>{@code allowedGuildIds} (required): the servers whose interactions are
 * answered, comma-separated. Fails closed: an interaction from any other guild
 * gets an ephemeral refusal.</li>
 * <li>{@code channelId} (required in D1): the text channel this integration
 * answers in. Threads EDDI starts under it belong to it too. Discord has no DM
 * path over HTTP interactions without a global command, which D1 does not
 * register, so a channel-less Discord integration is refused and the type never
 * emits an application key.</li>
 * <li>{@code commandName}: the slash command, lower-case, 1–32 characters;
 * default {@code eddi}.</li>
 * <li>{@code hitlApproverUserIds}: reserved for D2 approvals; validated, not
 * used yet.</li>
 * <li>{@code mode}: {@code interactions} (the default). {@code gateway} is D3
 * and refused until it exists.</li>
 * </ul>
 * <p>
 * Who may declare an {@code applicationId}: the save-time proof
 * ({@link DiscordApplicationProof}) asks Discord, with the connection's bot
 * token, for the application it belongs to and for the channel; its id and
 * verify key must be the declared ones and the channel must be a text channel
 * of an allowed guild. Only someone who may use a connection holding that
 * application's bot token can therefore claim its traffic.
 * <p>
 * A pure bean: the channel type registry builds every descriptor in its own
 * constructor, so this class injects nothing.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordChannelType implements ChannelTypeDescriptor {

    public static final String ID = "discord";

    public static final String KEY_APPLICATION_ID = "applicationId";
    public static final String KEY_PUBLIC_KEY = "publicKey";
    public static final String KEY_ALLOWED_GUILD_IDS = "allowedGuildIds";
    public static final String KEY_COMMAND_NAME = "commandName";
    public static final String KEY_HITL_APPROVERS = "hitlApproverUserIds";
    public static final String KEY_MODE = "mode";

    public static final String MODE_INTERACTIONS = "interactions";
    public static final String MODE_GATEWAY = "gateway";
    public static final String DEFAULT_COMMAND_NAME = "eddi";

    /** Where every bot-token call goes. */
    public static final URI API_ORIGIN = URI.create("https://discord.com");

    /** The versioned REST base under {@link #API_ORIGIN}. */
    public static final String API_BASE = "https://discord.com/api/v10";

    private static final Set<String> ALLOWED_KEYS = Set.of(KEY_APPLICATION_ID, KEY_PUBLIC_KEY, KEY_CONNECTION, KEY_ALLOWED_GUILD_IDS,
            KEY_CHANNEL_ID, KEY_COMMAND_NAME, KEY_HITL_APPROVERS, KEY_MODE);

    /** A Discord snowflake: a 64-bit unsigned integer in decimal, 17–20 digits. */
    private static final Pattern SNOWFLAKE = Pattern.compile("^[1-9][0-9]{16,19}$");

    private static final Pattern PUBLIC_KEY = Pattern.compile("^[0-9a-fA-F]{64}$");

    /**
     * A chat-input command name as Discord accepts it, restricted to lower-case
     * ASCII: Discord also allows other scripts, which a save-time check cannot
     * judge.
     */
    private static final Pattern COMMAND_NAME = Pattern.compile("^[a-z0-9_-]{1,32}$");

    @Override
    public String id() {
        return ID;
    }

    @Override
    public boolean connectionBacked() {
        return true;
    }

    @Override
    public Optional<Set<String>> allowedPlatformConfigKeys() {
        return Optional.of(ALLOWED_KEYS);
    }

    @Override
    public Set<AuthType> acceptedConnectionAuthTypes() {
        return Set.of(AuthType.STATIC);
    }

    @Override
    public Optional<URI> apiOrigin() {
        return Optional.of(API_ORIGIN);
    }

    @Override
    public boolean supportsObserveMode() {
        // Observe mode needs the Gateway and MESSAGE_CONTENT (D3).
        return false;
    }

    @Override
    public Optional<String> applicationId(Map<String, String> platformConfig) {
        String id = platformConfig == null ? null : platformConfig.get(KEY_APPLICATION_ID);
        return isSnowflake(id) ? Optional.of(id) : Optional.empty();
    }

    /**
     * {@code channelId} only. Never the application key: D1 has no channel-less
     * integration, and a channel-bound one must not claim the application's DMs.
     */
    @Override
    public List<String> routingKeys(String resourceId, Map<String, String> platformConfig) {
        String channelId = platformConfig == null ? null : platformConfig.get(KEY_CHANNEL_ID);
        return channelId == null || channelId.isBlank() ? List.of() : List.of(channelId);
    }

    @Override
    public List<String> validate(Map<String, String> platformConfig) {
        Map<String, String> pc = platformConfig == null ? Map.of() : platformConfig;
        List<String> errors = new ArrayList<>();
        if (!isSnowflake(pc.get(KEY_APPLICATION_ID))) {
            errors.add("platformConfig.applicationId is required: the Discord application id (a snowflake, 17-20 digits).");
        }
        String publicKey = pc.get(KEY_PUBLIC_KEY);
        if (publicKey == null || !PUBLIC_KEY.matcher(publicKey).matches()) {
            errors.add("platformConfig.publicKey is required: the application's public key from the Developer Portal (64 hex characters).");
        }
        String allowed = pc.get(KEY_ALLOWED_GUILD_IDS);
        if (allowed == null || allowed.isBlank()) {
            errors.add("platformConfig.allowedGuildIds is required: the ids of the servers whose interactions are answered, "
                    + "comma-separated. Interactions from any other server are refused.");
        } else if (snowflakeList(allowed).isEmpty()) {
            errors.add("platformConfig.allowedGuildIds must be a comma-separated list of server ids (snowflakes).");
        }
        String channelId = pc.get(KEY_CHANNEL_ID);
        if (channelId == null || channelId.isBlank()) {
            errors.add("platformConfig.channelId is required: the text channel the integration answers in. Discord direct "
                    + "messages are not supported over HTTP interactions yet.");
        } else if (!isSnowflake(channelId)) {
            errors.add("platformConfig.channelId must be a Discord channel id (a snowflake).");
        }
        String commandName = pc.get(KEY_COMMAND_NAME);
        if (commandName != null && !commandName.isEmpty() && !COMMAND_NAME.matcher(commandName).matches()) {
            errors.add("platformConfig.commandName must be 1-32 lower-case letters, digits, '-' or '_'.");
        }
        String approvers = pc.get(KEY_HITL_APPROVERS);
        if (approvers != null && !approvers.isBlank() && snowflakeList(approvers).isEmpty()) {
            errors.add("platformConfig.hitlApproverUserIds must be a comma-separated list of Discord user ids (snowflakes).");
        }
        String mode = pc.get(KEY_MODE);
        if (mode != null && !mode.isEmpty() && !MODE_INTERACTIONS.equals(mode)) {
            errors.add(MODE_GATEWAY.equals(mode)
                    ? "platformConfig.mode 'gateway' is not available yet: use 'interactions'."
                    : "platformConfig.mode must be 'interactions'.");
        }
        return errors;
    }

    /** The integration's slash command name. */
    public static String commandName(Map<String, String> platformConfig) {
        String name = platformConfig == null ? null : platformConfig.get(KEY_COMMAND_NAME);
        return name == null || name.isBlank() ? DEFAULT_COMMAND_NAME : name;
    }

    /** The public key, lower-case, or {@code null} when absent or malformed. */
    public static String publicKey(Map<String, String> platformConfig) {
        String key = platformConfig == null ? null : platformConfig.get(KEY_PUBLIC_KEY);
        return key != null && PUBLIC_KEY.matcher(key).matches() ? key.toLowerCase(Locale.ROOT) : null;
    }

    /**
     * The guilds an integration answers, or an empty set when the list is missing
     * or malformed — so a broken document answers nobody.
     */
    public static Set<String> allowedGuilds(Map<String, String> platformConfig) {
        return Set.copyOf(snowflakeList(platformConfig == null ? null : platformConfig.get(KEY_ALLOWED_GUILD_IDS)));
    }

    public static boolean isSnowflake(String value) {
        return value != null && SNOWFLAKE.matcher(value).matches();
    }

    /**
     * The ids of a comma-separated list, or an empty list when it is blank or any
     * entry is not a snowflake.
     */
    static List<String> snowflakeList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Set<String> values = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!isSnowflake(trimmed)) {
                return List.of();
            }
            values.add(trimmed);
        }
        return List.copyOf(values);
    }
}
