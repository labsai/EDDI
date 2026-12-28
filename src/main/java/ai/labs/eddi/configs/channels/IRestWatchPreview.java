/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.integrations.watch.WatchViews;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Preview of a source watch that is not saved yet. The same roles as saving a
 * channel integration, because it fetches addresses the caller chose.
 */
@Path("/channelstore/watch")
@Tag(name = "Integrations / Channels", description = "Channel integration configuration (Slack, webhook, email, watch)")
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestWatchPreview {

    @POST
    @Path("/preview")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read the sources of a draft 'watch' block and show which items its filter would let through. Stores "
            + "nothing and starts nothing. At most 10 previews a minute per caller. Titles and summaries are text from the feed.")
    WatchViews.Preview preview(WatchSettings settings);
}
