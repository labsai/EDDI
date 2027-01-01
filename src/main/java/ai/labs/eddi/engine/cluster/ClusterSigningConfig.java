/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.cluster;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Settings of the signed cluster control plane (C4 of the cluster
 * production-readiness review): an HMAC key that every EDDI node holds and NATS
 * does not, with which node RPCs, their replies and cluster events are signed.
 * <p>
 * Kept apart from {@link ClusterConfig} on purpose: the key is a secret, it is
 * mounted from a Kubernetes Secret or a vault rather than the NATS credentials,
 * and whoever holds only the NATS credentials must not be able to produce a
 * message another node accepts.
 * <ul>
 * <li>{@code eddi.cluster.signing.key} — the current key (at least
 * {@value #MIN_KEY_LENGTH} characters). Unset: messages go out unsigned and a
 * WARN says so at boot — existing installs keep working.</li>
 * <li>{@code eddi.cluster.signing.previous-keys} — keys still accepted for
 * verification during a rotation (comma-separated).</li>
 * <li>{@code eddi.cluster.signing.required} — {@code false} (default): an
 * unsigned message is still accepted (counted and logged), which is what lets a
 * node of the previous version take part in a rolling upgrade. {@code true}:
 * unsigned messages are refused, and a node without a key refuses to
 * start.</li>
 * <li>{@code eddi.cluster.signing.max-age} — how old (or how far in the future)
 * a signed RPC may be; also the window in which a repeated nonce is refused.
 * Events use the event retention instead, because a reconnecting node
 * legitimately receives events that old.</li>
 * <li>{@code eddi.cluster.signing.max-remembered-nonces} — how many unexpired
 * nonces a node remembers against a replay; unset, sized from the event
 * retention ({@link #maxRememberedNonces()}). A nonce is kept until its own
 * message expires; a node holding this many refuses further signed messages
 * (counted as {@code nonce_capacity}) rather than forget a nonce that could
 * still be replayed.</li>
 * </ul>
 * Field-injected with defaults, like {@link ClusterConfig}; tests use
 * {@link #of}.
 */
@ApplicationScoped
public class ClusterSigningConfig {

    /**
     * The shortest key accepted: 32 characters, i.e. at least 128 bits of a random
     * token.
     */
    public static final int MIN_KEY_LENGTH = 32;

    @ConfigProperty(name = "eddi.cluster.signing.key")
    Optional<String> key = Optional.empty();

    @ConfigProperty(name = "eddi.cluster.signing.previous-keys")
    Optional<List<String>> previousKeys = Optional.empty();

    @ConfigProperty(name = "eddi.cluster.signing.required", defaultValue = "false")
    boolean required;

    @ConfigProperty(name = "eddi.cluster.signing.max-age", defaultValue = "60s")
    Duration maxAge = Duration.ofSeconds(60);

    /**
     * The least {@code eddi.cluster.signing.max-remembered-nonces} is when it is
     * not set; what it was for every retention before it was sized from it.
     */
    public static final long DEFAULT_MAX_REMEMBERED_NONCES = 500_000L;
    /**
     * The most it is when it is not set. A remembered nonce takes some 200 bytes of
     * heap, so a retention of days must not size the cache beyond a few hundred
     * megabytes on its own; an operator who wants that sets the property.
     */
    public static final long MAX_DERIVED_NONCES = 2_000_000L;
    /** The retention {@link #DEFAULT_MAX_REMEMBERED_NONCES} was sized for. */
    static final Duration DEFAULT_EVENTS_MAX_AGE = Duration.ofHours(1);

    @ConfigProperty(name = "eddi.cluster.signing.max-remembered-nonces")
    Optional<Long> maxRememberedNonces = Optional.empty();

    /**
     * How long the event stream keeps an event, and so how long an event's nonce is
     * remembered.
     */
    @ConfigProperty(name = "eddi.cluster.events.max-age", defaultValue = "1h")
    Duration eventsMaxAge = DEFAULT_EVENTS_MAX_AGE;

    public static ClusterSigningConfig of(String key, List<String> previousKeys, boolean required, Duration maxAge) {
        ClusterSigningConfig config = new ClusterSigningConfig();
        config.key = Optional.ofNullable(key).filter(k -> !k.isBlank());
        config.previousKeys = Optional.ofNullable(previousKeys);
        config.required = required;
        config.maxAge = maxAge;
        return config;
    }

    public Optional<String> key() {
        return key.map(String::trim).filter(k -> !k.isEmpty());
    }

    public List<String> previousKeys() {
        return previousKeys.orElse(List.of()).stream().map(String::trim).filter(k -> !k.isEmpty()).toList();
    }

    public boolean required() {
        return required;
    }

    public Duration maxAge() {
        return maxAge;
    }

    /**
     * The configured limit as it is, or — unset or not positive — one that lets a
     * cluster send events at the same rate whatever its event retention:
     * {@link #DEFAULT_MAX_REMEMBERED_NONCES} for the default hour, in proportion
     * for a longer one up to {@link #MAX_DERIVED_NONCES}, never less for a shorter
     * one.
     */
    public long maxRememberedNonces() {
        return maxRememberedNonces.filter(configured -> configured > 0).orElseGet(() -> {
            double share = eventsMaxAge == null ? 1 : (double) eventsMaxAge.toMillis() / DEFAULT_EVENTS_MAX_AGE.toMillis();
            return Math.clamp((long) (DEFAULT_MAX_REMEMBERED_NONCES * share), DEFAULT_MAX_REMEMBERED_NONCES, MAX_DERIVED_NONCES);
        });
    }

    /** For tests: a small nonce capacity, so it can be reached. */
    public ClusterSigningConfig withMaxRememberedNonces(long max) {
        this.maxRememberedNonces = Optional.of(max);
        return this;
    }

    /** For tests: another event retention. */
    public ClusterSigningConfig withEventsMaxAge(Duration retention) {
        this.eventsMaxAge = retention;
        return this;
    }
}
