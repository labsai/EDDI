/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Duration;
import java.util.Optional;

/**
 * The {@code eddi.audit.checkpoints.publish.*} settings: where checkpoint roots
 * are sent outside the deployment. Every sink is off by default.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class AuditCheckpointPublicationSettings {

    /** Bounds of {@code max-per-run}. */
    static final int MAX_MAX_PER_RUN = 1_000;

    /** Bounds of the webhook timeout. */
    static final Duration MIN_TIMEOUT = Duration.ofSeconds(1);
    static final Duration MAX_TIMEOUT = Duration.ofSeconds(60);

    private final boolean logEnabled;
    private final boolean webhookEnabled;
    private final String webhookUrl;
    private final String webhookAuthHeader;
    private final String webhookAuthSecret;
    private final Duration webhookTimeout;
    private final int maxPerRun;

    @Inject
    public AuditCheckpointPublicationSettings(
            @ConfigProperty(name = "eddi.audit.checkpoints.publish.log.enabled", defaultValue = "false") boolean logEnabled,
            @ConfigProperty(name = "eddi.audit.checkpoints.publish.webhook.enabled", defaultValue = "false") boolean webhookEnabled,
            @ConfigProperty(name = "eddi.audit.checkpoints.publish.webhook.url") Optional<String> webhookUrl,
            @ConfigProperty(name = "eddi.audit.checkpoints.publish.webhook.auth-header", defaultValue = "Authorization") String webhookAuthHeader,
            @ConfigProperty(name = "eddi.audit.checkpoints.publish.webhook.auth-secret") Optional<String> webhookAuthSecret,
            @ConfigProperty(name = "eddi.audit.checkpoints.publish.webhook.timeout", defaultValue = "PT10S") Duration webhookTimeout,
            @ConfigProperty(name = "eddi.audit.checkpoints.publish.max-per-run", defaultValue = "100") int maxPerRun) {
        this.logEnabled = logEnabled;
        this.webhookEnabled = webhookEnabled;
        this.webhookUrl = blankToNull(webhookUrl);
        this.webhookAuthHeader = webhookAuthHeader == null || webhookAuthHeader.isBlank() ? "Authorization" : webhookAuthHeader.strip();
        this.webhookAuthSecret = blankToNull(webhookAuthSecret);
        this.webhookTimeout = webhookTimeout == null || webhookTimeout.compareTo(MIN_TIMEOUT) < 0
                ? MIN_TIMEOUT
                : webhookTimeout.compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : webhookTimeout;
        this.maxPerRun = Math.clamp(maxPerRun, 1, MAX_MAX_PER_RUN);
    }

    private static String blankToNull(Optional<String> value) {
        return value == null ? null : value.map(String::strip).filter(v -> !v.isEmpty()).orElse(null);
    }

    /**
     * Whether each checkpoint is written as one INFO line to the publication
     * logger.
     */
    public boolean logEnabled() {
        return logEnabled;
    }

    /** Whether each checkpoint is POSTed to {@link #webhookUrl()}. */
    public boolean webhookEnabled() {
        return webhookEnabled;
    }

    /** The https URL the webhook sink posts to, or null when none is set. */
    public String webhookUrl() {
        return webhookUrl;
    }

    /** Name of the header that carries {@link #webhookAuthSecret()}'s value. */
    public String webhookAuthHeader() {
        return webhookAuthHeader;
    }

    /**
     * Name of the vault secret whose value is sent in {@link #webhookAuthHeader()}
     * (for example {@code checkpoint-webhook-auth}, holding {@code Bearer …}), or
     * null for no such header. A name, not a value: the plaintext never appears in
     * the configuration.
     */
    public String webhookAuthSecret() {
        return webhookAuthSecret;
    }

    /** Timeout of one webhook call, between one second and one minute. */
    public Duration webhookTimeout() {
        return webhookTimeout;
    }

    /** Checkpoints delivered to one sink per pass at most (1 to 1000). */
    public int maxPerRun() {
        return maxPerRun;
    }
}
