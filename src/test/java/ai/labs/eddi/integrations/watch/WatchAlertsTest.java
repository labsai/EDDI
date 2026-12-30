/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.alerts.AlertDispatcher;
import ai.labs.eddi.engine.alerts.AlertEngine;
import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.integrations.watch.WatchIntegrationDirectory.WatchIntegration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class WatchAlertsTest {

    @Test
    @DisplayName("the alert worker evaluates a watch event for the organisation that raised it")
    void theOrgBindingTravelsToTheAlertWorker() throws Exception {
        var dispatcher = mock(AlertDispatcher.class);
        var engine = mock(AlertEngine.class);
        var seen = new AtomicReference<Optional<OrgId>>();
        doAnswer(a -> {
            seen.set(OrgContext.current());
            return null;
        }).when(engine).evaluateWatch(any());

        OrgContext.runAs(OrgId.DEFAULT, () -> new WatchAlerts(dispatcher, engine)
                .report(new WatchIntegration("w1", new ChannelIntegrationConfiguration()), WatchAlertEvent.ITEMS_FAILED, 1));

        var task = ArgumentCaptor.forClass(Runnable.class);
        verify(dispatcher).submit(task.capture());
        var worker = new Thread(task.getValue());
        worker.start();
        worker.join();
        assertEquals(Optional.of(OrgId.DEFAULT), seen.get());
    }
}
