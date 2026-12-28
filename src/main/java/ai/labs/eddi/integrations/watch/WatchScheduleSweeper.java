/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.engine.org.OrgJobs;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Gives every watch its poll schedule back when it is missing or has another
 * interval (an integration imported or written around the REST store).
 */
@ApplicationScoped
public class WatchScheduleSweeper {

    private static final Logger LOGGER = Logger.getLogger(WatchScheduleSweeper.class);

    private final WatchIntegrationDirectory directory;
    private final WatchPollScheduler scheduler;
    private final WatchMetrics metrics;

    @Inject
    public WatchScheduleSweeper(WatchIntegrationDirectory directory, WatchPollScheduler scheduler, WatchMetrics metrics) {
        this.directory = directory;
        this.scheduler = scheduler;
        this.metrics = metrics;
    }

    @Scheduled(every = "${eddi.watch.sweep-interval:5m}", delayed = "90s", identity = "watch-schedule-sweeper",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweep() {
        OrgJobs.run("job:WatchScheduleSweeper.sweep", this::ensureSchedules);
    }

    void ensureSchedules() {
        metrics.refreshPending();
        try {
            for (var integration : directory.scan()) {
                try {
                    scheduler.sync(integration.id(), integration.settings());
                } catch (Exception e) {
                    LOGGER.warnf("Watch %s: its poll schedule could not be checked: %s", sanitize(integration.id()),
                            sanitize(e.getMessage()));
                }
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("The watch schedule sweep failed: %s", sanitize(e.getMessage()));
        }
    }
}
