/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import io.micrometer.core.instrument.MeterRegistry;

import static org.mockito.Mockito.mock;

/**
 * A real {@link HitlTimeoutHandler} for tests outside this package, whose
 * injection points are package-private.
 */
public final class HitlTimeoutHandlers {

    private HitlTimeoutHandlers() {
    }

    /** The handler, deciding regular conversations through {@code service}. */
    public static HitlTimeoutHandler of(IConversationService service, MeterRegistry meterRegistry) {
        var handler = new HitlTimeoutHandler();
        handler.conversationService = service;
        handler.groupConversationService = mock(IGroupConversationService.class);
        handler.meterRegistry = meterRegistry;
        return handler;
    }
}
