/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import java.time.Duration;
import java.time.InstantSource;

/** Lets a test of another package decide when a render pause is over. */
public final class RenderTriesFixture {

    /** What a page says that is left alone for a while. */
    public static final String PAGE_PAUSED = RenderTries.PAGE_PAUSED;
    public static final String DOCUMENT_PAUSED = RenderTries.DOCUMENT_PAUSED;
    public static final String ONLY_SLOW_PAGES = DocumentStructureService.ONLY_SLOW_PAGES;
    public static final String PAGE_TOO_SLOW = DocumentStructureService.PAGE_TOO_SLOW;
    public static final String RENDER_DISABLED = DocumentStructureService.RENDER_DISABLED;

    private RenderTriesFixture() {
    }

    public static DocumentStructureService withClock(DocumentStructureService service, InstantSource clock) {
        service.renderTries(new RenderTries(clock, 100));
        return service;
    }

    /** How long a writer of a manifest waits for another one of the same node. */
    public static void lockWait(DocumentStructureService service, Duration wait) {
        service.manifestLockWait(wait);
    }
}
