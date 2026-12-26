/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Whether a Slack integration's declared workspace
 * ({@code platformConfig.teamId}) is the workspace its bot token belongs to.
 * <p>
 * The workspace part of a Slack user's EDDI id ({@code slack:<team>:<user>})
 * comes from that declaration, and both it and the signing secret are chosen by
 * whoever saves the integration. Without a check an editor could declare
 * another integration's workspace, sign events naming any of its users, and run
 * turns — with their long-term memory — as them (inbound-channels-2). Slack
 * vouches for which workspace a bot token was issued for, answered by
 * {@code auth.test}, and a declaration is honoured only when the two agree.
 * <p>
 * That alone is not enough: the token is a vault reference the editor writes,
 * so naming another integration's reference would make Slack vouch for that
 * integration's workspace. {@code RestChannelIntegrationStore} therefore
 * refuses a save that declares another integration's {@code teamId}, or uses
 * its {@code botToken} reference, unless the saver may edit that integration.
 * <p>
 * Answers are cached per token (by digest, never the token itself): a match for
 * an hour, a refusal for five minutes, so one {@code auth.test} is made per
 * integration per hour rather than per event. A Slack outage is not cached; the
 * caller answers it with a retryable status, and Slack redelivers the event.
 */
@ApplicationScoped
public class SlackWorkspaceVerifier {

    private static final Logger LOGGER = Logger.getLogger(SlackWorkspaceVerifier.class);

    /** A Slack workspace id: {@code T} and upper-case letters or digits. */
    static final Pattern TEAM_ID = Pattern.compile("T[A-Z0-9]{2,30}");

    /** Whether {@code value} has the form of a Slack workspace id. */
    public static boolean isWorkspaceId(String value) {
        return value != null && TEAM_ID.matcher(value).matches();
    }

    static final Duration MATCH_TTL = Duration.ofHours(1);
    static final Duration REFUSAL_TTL = Duration.ofMinutes(5);
    private static final int MAX_ENTRIES = 10_000;

    /** The outcome of {@link #verify}. */
    public enum Outcome {
        /** The token belongs to the declared workspace. */
        VERIFIED,
        /**
         * The declaration is malformed, there is no token, Slack refused the token, or
         * the token belongs to another workspace.
         */
        REFUSED,
        /** Slack could not be asked right now. */
        UNAVAILABLE
    }

    private record Answer(Optional<String> team, Instant expires) {
    }

    private final SlackWebApiClient slack;
    private final Clock clock;
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();

    @Inject
    public SlackWorkspaceVerifier(SlackWebApiClient slack) {
        this(slack, Clock.systemUTC());
    }

    SlackWorkspaceVerifier(SlackWebApiClient slack, Clock clock) {
        this.slack = slack;
        this.clock = clock;
    }

    /**
     * @param botToken
     *            the integration's resolved bot token (without {@code Bearer })
     * @param declaredTeam
     *            the integration's {@code platformConfig.teamId}
     */
    public Outcome verify(String botToken, String declaredTeam) {
        if (declaredTeam == null || !TEAM_ID.matcher(declaredTeam).matches() || botToken == null || botToken.isBlank()) {
            return Outcome.REFUSED;
        }
        Workspace workspace = workspaceOf(botToken);
        if (workspace.outcome() == Outcome.UNAVAILABLE) {
            return Outcome.UNAVAILABLE;
        }
        return declaredTeam.equals(workspace.team()) ? Outcome.VERIFIED : Outcome.REFUSED;
    }

    /**
     * The workspace a bot token belongs to, as Slack answers it.
     *
     * @param outcome
     *            {@link Outcome#VERIFIED} with the workspace in {@code team};
     *            {@link Outcome#REFUSED} when there is no token, Slack refused it,
     *            or its answer names no workspace; {@link Outcome#UNAVAILABLE} when
     *            Slack could not be asked
     * @param team
     *            the workspace id, only with {@code VERIFIED}
     */
    public record Workspace(Outcome outcome, String team) {
    }

    /**
     * Which workspace {@code botToken} was issued for — for an integration that
     * declares no {@code teamId}: the workspace of the user ids its events create
     * is then the one Slack names for its token, never one the event's body claims.
     * Same cache as {@link #verify}.
     *
     * @param botToken
     *            the integration's resolved bot token (without {@code Bearer })
     */
    public Workspace workspaceOf(String botToken) {
        if (botToken == null || botToken.isBlank()) {
            return new Workspace(Outcome.REFUSED, null);
        }
        String key = digest(botToken);
        Instant now = clock.instant();
        Answer answer = answers.get(key);
        if (answer == null || !answer.expires().isAfter(now)) {
            Optional<String> team;
            try {
                team = slack.workspaceOf("Bearer " + botToken);
            } catch (SlackDeliveryException e) {
                LOGGER.warnf("Could not ask Slack which workspace an integration's bot token belongs to: %s", e.getMessage());
                return new Workspace(Outcome.UNAVAILABLE, null);
            }
            // Only a well-formed workspace id is believed: it becomes part of a user id.
            team = team.filter(id -> TEAM_ID.matcher(id).matches());
            if (answers.size() >= MAX_ENTRIES) {
                answers.clear();
            }
            answer = new Answer(team, now.plus(team.isPresent() ? MATCH_TTL : REFUSAL_TTL));
            answers.put(key, answer);
        }
        return answer.team().map(team -> new Workspace(Outcome.VERIFIED, team)).orElseGet(() -> new Workspace(Outcome.REFUSED, null));
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
