/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Duration;

/**
 * The {@code eddi.audit.checkpoints.*} settings, with out-of-range values
 * pulled back to something that works instead of failing startup.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class AuditCheckpointSettings {

    /** Shortest period between two checkpoint runs. */
    static final Duration MIN_INTERVAL = Duration.ofMinutes(1);

    /**
     * Longest accepted period. {@code Duration.toMillis()} throws beyond about 292
     * million years, which would fail every scheduled run.
     */
    static final Duration MAX_DURATION = Duration.ofDays(3650);

    /** Bounds of {@code max-entries}. */
    static final int MIN_MAX_ENTRIES = 1;
    static final int MAX_MAX_ENTRIES = 100_000;

    /**
     * Highest key version. Listing the keys reads the vault once per version up to
     * the current one, so the number is kept small.
     */
    static final int MAX_KEY_VERSION = 1_000;

    private final boolean enabled;
    private final Duration interval;
    private final Duration settleDelay;
    private final Duration lookback;
    private final int maxEntries;
    private final int keyVersion;

    @Inject
    public AuditCheckpointSettings(@ConfigProperty(name = "eddi.audit.checkpoints.enabled", defaultValue = "false") boolean enabled,
            @ConfigProperty(name = "eddi.audit.checkpoints.interval", defaultValue = "PT1H") Duration interval,
            @ConfigProperty(name = "eddi.audit.checkpoints.settle-delay", defaultValue = "PT5M") Duration settleDelay,
            @ConfigProperty(name = "eddi.audit.checkpoints.lookback", defaultValue = "PT6H") Duration lookback,
            @ConfigProperty(name = "eddi.audit.checkpoints.max-entries", defaultValue = "10000") int maxEntries,
            @ConfigProperty(name = "eddi.audit.checkpoints.key-version", defaultValue = "1") int keyVersion) {
        this.enabled = enabled;
        this.interval = interval == null || interval.compareTo(MIN_INTERVAL) < 0 ? MIN_INTERVAL : cap(interval);
        this.settleDelay = settleDelay == null || settleDelay.isNegative() ? Duration.ZERO : cap(settleDelay);
        this.lookback = lookback == null || lookback.isNegative() ? Duration.ZERO : cap(lookback);
        this.maxEntries = Math.clamp(maxEntries, MIN_MAX_ENTRIES, MAX_MAX_ENTRIES);
        this.keyVersion = Math.clamp(keyVersion, 1, MAX_KEY_VERSION);
    }

    private static Duration cap(Duration value) {
        return value.compareTo(MAX_DURATION) > 0 ? MAX_DURATION : value;
    }

    /** Whether the scheduled job writes checkpoints. Off by default. */
    public boolean enabled() {
        return enabled;
    }

    /** Period of the scheduled job, at least one minute. */
    public Duration interval() {
        return interval;
    }

    /**
     * How far behind the clock a checkpoint's window ends. Entries reach the store
     * a flush interval (and, on a failing store, some retries) after the event they
     * record, so a window that ended at "now" would close before its last entries
     * arrived.
     */
    public Duration settleDelay() {
        return settleDelay;
    }

    /**
     * How far before the previous checkpoint's window end a run looks for entries
     * that arrived after their window had closed, to cover them in the next
     * checkpoint.
     */
    public Duration lookback() {
        return lookback;
    }

    /** Target number of leaves per checkpoint; a backlog is cut into several. */
    public int maxEntries() {
        return maxEntries;
    }

    /** Version of the checkpoint key new checkpoints are signed with. */
    public int keyVersion() {
        return keyVersion;
    }
}
