/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;

/**
 * The source-watch meters. No integration, URL or title is ever a label.
 */
@ApplicationScoped
public class WatchMetrics {

    private static final long PENDING_CACHE_NANOS = Duration.ofSeconds(30).toNanos();

    private final MeterRegistry registry;
    private final IWatchItemLedger ledger;
    private final Timer pollDuration;

    private volatile long pending;
    private volatile long pendingReadAt;
    private volatile boolean pendingRead;

    @Inject
    public WatchMetrics(MeterRegistry registry, IWatchItemLedger ledger) {
        this.registry = registry;
        this.ledger = ledger;
        this.pollDuration = registry.timer("eddi_watch_poll_duration");
        Gauge.builder("eddi_watch_pending_items", this, WatchMetrics::pending).register(registry);
    }

    private double pending() {
        return pending;
    }

    /**
     * Reads the backlog, at most every 30 s. Called after a poll and by the sweep,
     * never by a scrape.
     */
    void refreshPending() {
        long now = System.nanoTime();
        if (!pendingRead || now - pendingReadAt > PENDING_CACHE_NANOS) {
            pendingReadAt = now;
            pendingRead = true;
            try {
                pending = ledger.countPending();
            } catch (RuntimeException e) {
                // Keep the last value; the store's own metrics show the outage.
            }
        }
    }

    void poll(String outcome, Duration took) {
        registry.counter("eddi_watch_polls_total", "outcome", outcome).increment();
        pollDuration.record(took);
    }

    void items(String result, long count) {
        if (count > 0) {
            registry.counter("eddi_watch_items_total", "result", result).increment(count);
        }
    }

    void delivery(String target, String outcome) {
        registry.counter("eddi_watch_deliveries_total", "target", target, "outcome", outcome).increment();
    }

    void possibleGap() {
        registry.counter("eddi_watch_possible_gaps_total").increment();
    }
}
