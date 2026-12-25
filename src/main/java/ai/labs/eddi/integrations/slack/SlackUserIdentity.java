/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import java.util.regex.Pattern;

/**
 * How a Slack user is named inside EDDI.
 * <p>
 * EDDI used to take the raw Slack user id ({@code U0123ABCD}) as the
 * conversation's {@code userId}. That id lives in the same namespace as OIDC
 * principals, REST callers and every other channel, so a Keycloak user whose
 * principal happened to equal a Slack id — or who chose it, where usernames are
 * self-service — shared that Slack user's long-term memories, passed ownership
 * checks on their conversations, and could export or erase their data. Slack
 * ids are also only unique per workspace, so two workspaces on one deployment
 * could collide with each other.
 * <p>
 * The EDDI user id is {@code slack:<team_id>:<user_id>}: prefixed so no other
 * identity source can produce it, and qualified by workspace. The workspace is
 * the one Slack vouches for: an integration's declared
 * {@code platformConfig.teamId} once Slack confirms its bot token belongs to
 * it, and otherwise the workspace Slack names for that token
 * ({@link SlackWorkspaceVerifier}). An id is never built without one. Up to 6.7
 * an integration that declared none produced {@code slack:<user_id>}; ids of
 * that form are no longer produced and no new conversation reads their memories
 * (an administrator can copy them, see {@code docs/slack-integration.md}).
 * <p>
 * <b>Compatibility with data stored under the raw id.</b> Handled in
 * {@link SlackEventHandler} and it is <b>adopt-only</b>: a thread whose
 * conversation mapping was stored under the raw id keeps its conversation — the
 * mapping is found by the raw id, re-keyed to the namespaced id, and the
 * conversation continues. That conversation still carries the raw id as its
 * owner (it is not rewritten), so it keeps loading the memories it always did.
 * There is deliberately <b>no</b> standalone move of long-term memory out of
 * the bare Slack-id namespace: that id carries no workspace and the namespace
 * is shared across every source, so a move keyed on the (attacker-supplied in a
 * signed event) team could relocate a victim's memories into another namespace
 * (review Finding B). A brand-new conversation therefore does not inherit
 * memories the raw id accumulated before namespacing.
 */
public final class SlackUserIdentity {

    /** Prefix of every EDDI user id derived from Slack. */
    public static final String PREFIX = "slack:";

    /**
     * Shape of a raw Slack user id: {@code U…} for a workspace user, {@code W…} for
     * an Enterprise Grid user. Anything else stored under a bare id is not a Slack
     * identity and is never migrated.
     */
    private static final Pattern RAW_SLACK_USER_ID = Pattern.compile("^[UW][A-Z0-9]{2,}$");

    private SlackUserIdentity() {
    }

    /**
     * The EDDI user id for a Slack user.
     *
     * @param teamId
     *            the workspace: the one the integration declares and Slack confirms
     *            for its bot token, or the one Slack names for that token when none
     *            is declared — never the event's own {@code team_id}
     * @param slackUserId
     *            the raw Slack user id
     * @return {@code slack:<team_id>:<user_id>}
     * @throws IllegalArgumentException
     *             when either part is missing or malformed
     */
    public static String eddiUserId(String teamId, String slackUserId) {
        if (!isValidSlackUserId(slackUserId)) {
            // The user component comes from a signed event, but "signed" only means
            // some configured app sent it. Without this check a teamless signer could
            // send user "T1:U2" and be named slack:T1:U2 - a workspace-qualified
            // victim - because the components are joined with ':'.
            throw new IllegalArgumentException("Not a Slack user id");
        }
        if (teamId == null || teamId.isBlank() || teamId.indexOf(':') >= 0) {
            // No id without its workspace: a team-less slack:<user> would be one
            // namespace shared by every integration that declares none.
            throw new IllegalArgumentException("A Slack user id needs the workspace it belongs to");
        }
        return PREFIX + teamId + ":" + slackUserId;
    }

    /**
     * Whether {@code userId} looks like a raw, pre-namespacing Slack user id — i.e.
     * a thread mapping stored under it may be adopted and re-keyed to the
     * namespaced identity (long-term memories are never moved).
     */
    public static boolean isLegacySlackUserId(String userId) {
        return userId != null && RAW_SLACK_USER_ID.matcher(userId).matches();
    }

    /**
     * Whether {@code slackUserId} has the shape of a Slack user id ({@code U…} or
     * {@code W…}, upper-case alphanumerics). Anything else - in particular a value
     * containing {@code ':'} - must not become part of an EDDI user id.
     */
    public static boolean isValidSlackUserId(String slackUserId) {
        return slackUserId != null && SLACK_USER_ID.matcher(slackUserId).matches();
    }

    /**
     * The team-less id an integration without a declared workspace produced up to
     * 6.7, {@code slack:<user_id>}: only for finding what was stored under it (a
     * thread mapping to adopt, memories an administrator copies). Never the owner
     * of a new conversation.
     */
    public static String teamlessUserId(String slackUserId) {
        if (!isValidSlackUserId(slackUserId)) {
            throw new IllegalArgumentException("Not a Slack user id");
        }
        return PREFIX + slackUserId;
    }

    /**
     * A Slack user id as an event carries it: {@code U…}/{@code W…}, no separator.
     */
    private static final Pattern SLACK_USER_ID = Pattern.compile("^[UW][A-Z0-9]{1,63}$");

    /**
     * Whether {@code userId} is a principal only Slack can have produced: the
     * namespaced {@code slack:} form. No other identity source can carry the prefix
     * — {@code ReservedPrincipals} refuses it at authentication, and a non-admin
     * cannot name another user id.
     * <p>
     * A raw, pre-namespacing id ({@link #isLegacySlackUserId}) does <b>not</b>
     * count: it is only a shape, and an OIDC principal named {@code U123ABC} has
     * the same shape. Treating it as Slack would let such a user own a conversation
     * behind a hand-made {@code channel:slack:...} trigger intent and have its HITL
     * outcome posted with that channel's bot token. A legacy thread mapping is
     * re-keyed to the namespaced id on the thread's next message
     * ({@link SlackEventHandler}), after which it qualifies.
     */
    public static boolean isSlackPrincipal(String userId) {
        return userId != null && userId.startsWith(PREFIX);
    }
}
