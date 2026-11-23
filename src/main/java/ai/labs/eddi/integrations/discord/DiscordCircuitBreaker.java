/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Stops one integration's Discord calls after repeated 401/403 answers.
 * <p>
 * Discord bans an IP temporarily after 10,000 401/403/429 answers in ten
 * minutes, and every integration of a deployment — every tenant's — shares that
 * IP's budget. A revoked bot token or a thread the bot lost access to would
 * otherwise keep spending it on every turn. After {@link #FAILURE_THRESHOLD}
 * consecutive 401/403 answers the breaker opens for {@link #OPEN_FOR}; the
 * first call after that is a probe, and one more 401/403 re-opens it at once. A
 * 2xx closes it; other answers leave the count as it is. Bot-token calls only:
 * an interaction-webhook call carries its own token.
 * <p>
 * Node-local on purpose: each node spends its own share and stops on its own,
 * and the state is gone after a restart, which retries with a fresh probe.
 *
 * @since 6.7.0
 */
final class DiscordCircuitBreaker {

    private static final Logger LOGGER = Logger.getLogger(DiscordCircuitBreaker.class);

    static final int FAILURE_THRESHOLD = 5;
    static final Duration OPEN_FOR = Duration.ofMinutes(10);

    /** The most integrations tracked; beyond it the oldest closed entries go. */
    static final int MAX_ENTRIES = 10_000;

    private record State(int failures, Instant openUntil) {
    }

    private final ConcurrentHashMap<String, State> states = new ConcurrentHashMap<>();
    private final Clock clock;
    private final DiscordMetrics metrics;

    DiscordCircuitBreaker(Clock clock, DiscordMetrics metrics) {
        this.clock = clock;
        this.metrics = metrics;
    }

    /** Whether calls for {@code key} may go out now. */
    boolean allows(String key) {
        State state = states.get(key);
        return state == null || state.openUntil() == null || !clock.instant().isBefore(state.openUntil());
    }

    /** Records an answer for {@code key}. */
    void record(String key, int status) {
        if (status != 401 && status != 403) {
            // Only a success closes it: a 404 for a deleted message says nothing about
            // whether the token is still good.
            if (status >= 200 && status < 300) {
                states.remove(key);
            }
            return;
        }
        if (states.size() >= MAX_ENTRIES && !states.containsKey(key)) {
            states.entrySet().removeIf(e -> e.getValue().openUntil() == null);
        }
        boolean openBefore = !allows(key);
        State next = states.compute(key, (k, current) -> {
            int failures = (current == null ? 0 : current.failures()) + 1;
            boolean wasOpen = current != null && current.openUntil() != null;
            if (failures >= FAILURE_THRESHOLD || wasOpen) {
                return new State(failures, clock.instant().plus(OPEN_FOR));
            }
            return new State(failures, null);
        });
        if (next.openUntil() != null && !openBefore) {
            LOGGER.warnf("[DISCORD] Integration '%s' got %d consecutive 401/403 answers — pausing its Discord calls for %d minutes",
                    sanitize(key), FAILURE_THRESHOLD, OPEN_FOR.toMinutes());
            metrics.circuitOpened();
        }
    }
}
