/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.usersurvey;

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.resteasy.reactive.NoCache;

/**
 * Whether the Manager asks administrators to take the EDDI user survey, and
 * what they answered. Administrators only: nobody else is asked.
 */
@Path("/administration/user-survey")
@Tag(name = "Operations / User survey", description = "The Manager's invitation to the EDDI user survey. EDDI itself sends nothing")
@RolesAllowed("eddi-admin")
public interface IRestUserSurvey {

    /** The request body of {@link #answer(Response)}. */
    record Response(UserSurveyService.Answer answer) {
    }

    @GET
    @NoCache
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Should the survey card be shown?", description = "show is true from a week after an administrator first "
            + "opened the Manager until the survey was opened or declined. Always false while eddi.user-survey.enabled=false and on a "
            + "white-labelled deployment.")
    @APIResponse(responseCode = "200", description = "{show}")
    UserSurveyService.Status read();

    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Answer the survey card", description = "TAKEN (the survey was opened) and NEVER stop the card for the whole "
            + "deployment; LATER hides it for 30 days. The answer stays in this deployment's database.")
    @APIResponse(responseCode = "200", description = "The resulting status.")
    @APIResponse(responseCode = "400", description = "No answer in the body.")
    UserSurveyService.Status answer(Response response);
}
