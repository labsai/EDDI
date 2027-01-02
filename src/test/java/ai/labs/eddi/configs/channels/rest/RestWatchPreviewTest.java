/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.integrations.watch.WatchPreview;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RestWatchPreviewTest {

    private final WatchPreview preview = mock(WatchPreview.class);
    private final SecurityIdentity identity = mock(SecurityIdentity.class);
    private final RestWatchPreview rest = new RestWatchPreview(preview, identity);

    private static WatchSettings settings(String url) {
        return new WatchSettings(null, List.of(new WatchSettings.Source("a", null, url, null, null)), null, null, null, null, null, null);
    }

    @Test
    void anInvalidDraftIsRefusedBeforeAnythingIsFetched() {
        assertThrows(BadRequestException.class, () -> rest.preview(settings("http://127.0.0.1/feed")));
        assertThrows(BadRequestException.class, () -> rest.preview(null));
        verifyNoInteractions(preview);
    }

    @Test
    void overTheCallerLimitAnswers429() {
        when(identity.isAnonymous()).thenReturn(true);
        when(preview.tryAcquire(anyString())).thenReturn(false);

        var refused = assertThrows(WebApplicationException.class, () -> rest.preview(settings("https://example.org/feed")));

        assertEquals(429, refused.getResponse().getStatus());
    }
}
