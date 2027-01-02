/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.usersurvey;

import ai.labs.eddi.engine.org.PlatformPlane;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;

/** REST implementation of {@link IRestUserSurvey}. */
@ApplicationScoped
@PlatformPlane("the survey card is for the platform team, one answer per deployment")
public class RestUserSurvey implements IRestUserSurvey {

    private final UserSurveyService service;

    @Inject
    public RestUserSurvey(UserSurveyService service) {
        this.service = service;
    }

    @Override
    public UserSurveyService.Status read() {
        return service.status();
    }

    @Override
    public UserSurveyService.Status answer(Response response) {
        if (response == null || response.answer() == null) {
            throw new BadRequestException("A body with an 'answer' of TAKEN, LATER or NEVER is required");
        }
        return service.answer(response.answer());
    }
}
