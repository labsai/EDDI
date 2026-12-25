/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import java.util.Locale;

/**
 * The EDDI user id of a Teams user:
 * {@code teams:<appId>:<tenantId>:<aadObjectId>}, all lower-case GUIDs. The app
 * id is the bot the request's token was issued for, the one part of an activity
 * Microsoft vouches for. The tenant is the one the activity carried and that
 * passed the integration's tenant check; the object id is the user's Entra
 * object id, stable across chats and teams (the Teams-scoped {@code from.id} is
 * not used, as it differs per bot).
 * <p>
 * The bot is part of the id because the tenant and the object id are only what
 * the activity's body says: the token proves which bot is being called, not who
 * is writing to it. Without the bot, two integrations that accept one tenant
 * would name a person the same way. The cost is that one person talking to two
 * bots is two users, each with their own memories.
 * <p>
 * All three parts are validated as GUIDs before they are joined, so no value
 * can contain the {@code :} separator and name another bot's or tenant's user.
 * <p>
 * Like a Slack identity this is a channel identity, not an authenticated EDDI
 * login: conversations started with it are not verified principals, so a
 * {@code PER_USER} connection is never resolved for them.
 *
 * @since 6.8.0
 */
public final class TeamsUserIdentity {

    public static final String PREFIX = "teams:";

    private TeamsUserIdentity() {
    }

    /**
     * @param appId
     *            the bot's application id, from the verified token's audience
     * @throws IllegalArgumentException
     *             when a part is not a GUID
     */
    public static String eddiUserId(String appId, String tenantId, String aadObjectId) {
        if (!TeamsChannelType.isGuid(appId) || !TeamsChannelType.isGuid(tenantId) || !TeamsChannelType.isGuid(aadObjectId)) {
            throw new IllegalArgumentException("Teams application, tenant and user ids must be GUIDs");
        }
        return PREFIX + appId.toLowerCase(Locale.ROOT) + ":" + tenantId.toLowerCase(Locale.ROOT) + ":" + aadObjectId.toLowerCase(Locale.ROOT);
    }

    /**
     * The tenant of a Teams user, or {@code null} when the id is not one — an id
     * without its bot, as builds before the release wrote them, included.
     */
    static String tenantOf(String userId) {
        if (!isTeamsPrincipal(userId)) {
            return null;
        }
        String[] parts = userId.substring(PREFIX.length()).split(":", -1);
        return parts.length == 3 && TeamsChannelType.isGuid(parts[0]) && TeamsChannelType.isGuid(parts[1]) && TeamsChannelType.isGuid(parts[2])
                ? parts[1]
                : null;
    }

    public static boolean isTeamsPrincipal(String userId) {
        return userId != null && userId.startsWith(PREFIX);
    }
}
