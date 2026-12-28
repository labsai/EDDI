/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import ai.labs.eddi.configs.channels.IRestWatchPreview;
import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.integrations.watch.WatchPreview;
import ai.labs.eddi.integrations.watch.WatchViews;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;

import java.util.List;

/** See {@link IRestWatchPreview}. */
@ApplicationScoped
@OrgBound
public class RestWatchPreview implements IRestWatchPreview {

    private final WatchPreview preview;
    private final SecurityIdentity identity;

    @Inject
    public RestWatchPreview(WatchPreview preview, SecurityIdentity identity) {
        this.preview = preview;
        this.identity = identity;
    }

    @Override
    public WatchViews.Preview preview(WatchSettings settings) {
        if (settings == null) {
            throw new BadRequestException("The body must be a 'watch' block.");
        }
        List<String> errors = settings.validate();
        if (!errors.isEmpty()) {
            throw new BadRequestException(String.join(" ", errors));
        }
        String caller = identity == null || identity.isAnonymous() ? "anonymous" : OwnershipValidator.principalName(identity);
        if (!preview.tryAcquire(String.valueOf(caller))) {
            throw new WebApplicationException("Too many previews; wait a minute.", Response.status(429)
                    .entity("Too many previews; wait a minute.").build());
        }
        try {
            return preview.preview(settings);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServiceUnavailableException("The preview was interrupted.");
        }
    }
}
