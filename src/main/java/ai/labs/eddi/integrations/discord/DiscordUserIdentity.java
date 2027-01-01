/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

/**
 * How a Discord user is named inside EDDI: {@code discord:<userId>}.
 * <p>
 * Prefixed, so no OIDC principal, REST caller or other channel can produce it
 * (see {@code SlackUserIdentity} for why a bare platform id is unsafe). Not
 * qualified by guild or application: a Discord user id is a global snowflake,
 * the same person in every server, so the identity — and the long-term memory
 * under it — follows the user across servers and across the Discord
 * applications of one deployment. That is also why a deauthorization by one
 * application does not erase it by default (see
 * {@link DiscordAppEventHandler}).
 *
 * @since 6.7.0
 */
public final class DiscordUserIdentity {

    /** Prefix of every EDDI user id derived from Discord. */
    public static final String PREFIX = "discord:";

    private DiscordUserIdentity() {
    }

    /**
     * The EDDI user id of a Discord user.
     *
     * @throws IllegalArgumentException
     *             when {@code discordUserId} is not a snowflake: a value read from
     *             a signed payload is still checked, so it cannot smuggle a
     *             separator into the identity
     */
    public static String eddiUserId(String discordUserId) {
        if (!DiscordChannelType.isSnowflake(discordUserId)) {
            throw new IllegalArgumentException("Not a Discord user id");
        }
        return PREFIX + discordUserId;
    }
}
