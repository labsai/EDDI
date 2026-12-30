/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.engine.alerts.AlertDispatcher;
import ai.labs.eddi.engine.alerts.AlertEngine;
import ai.labs.eddi.engine.alerts.WatchOccurrence;
import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.integrations.watch.WatchIntegrationDirectory.WatchIntegration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.ZoneOffset;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Hands what happens to a watch to the alert rules. Never blocks and never
 * throws: a poll does not depend on alerting.
 */
@ApplicationScoped
public class WatchAlerts {

    private static final Logger LOGGER = Logger.getLogger(WatchAlerts.class);

    private final AlertDispatcher dispatcher;
    private final AlertEngine engine;

    Clock clock = Clock.systemUTC();

    @Inject
    public WatchAlerts(AlertDispatcher dispatcher, AlertEngine engine) {
        this.dispatcher = dispatcher;
        this.engine = engine;
    }

    void report(WatchIntegration integration, WatchAlertEvent event, int count) {
        report(integration, event, null, count);
    }

    void report(WatchIntegration integration, WatchAlertEvent event, WatchSettings.Source source, int count) {
        try {
            var occurrence = new WatchOccurrence(integration.id(), integration.configuration().getName(), event,
                    source == null ? null : source.id(), source == null ? null : source.effectiveLabel(), count,
                    clock.instant().atZone(ZoneOffset.UTC).toLocalDate());
            dispatcher.submit(OrgPropagation.wrap(() -> engine.evaluateWatch(occurrence)));
        } catch (RuntimeException e) {
            LOGGER.warnf("Watch %s: an alert could not be queued: %s", sanitize(integration.id()), sanitize(e.getMessage()));
        }
    }
}
