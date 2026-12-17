/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.engine.audit.rest.AdminActionSubject;
import ai.labs.eddi.engine.org.OrgBound;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.Response;

/**
 * Body-addressed twin of {@link RestGdprAdmin}: unpacks the user id and
 * delegates, so validation, the 200/207 decision and the logging are the path
 * routes' own and cannot drift from them.
 */
@ApplicationScoped
@OrgBound
public class RestGdprSubjectAdmin implements IRestGdprSubjectAdmin {

    private final RestGdprAdmin delegate;

    /** Names the subject for the audit filter, which never reads the body. */
    @Inject
    AdminActionSubject auditSubject;

    @Inject
    public RestGdprSubjectAdmin(RestGdprAdmin delegate) {
        this.delegate = delegate;
    }

    @Override
    public Response eraseUserData(GdprSubjectRequest request) {
        return delegate.deleteUserData(userId(request));
    }

    @Override
    public Response exportUserData(GdprSubjectRequest request) {
        return delegate.exportUserData(userId(request));
    }

    @Override
    public void restrictProcessing(GdprSubjectRequest request) {
        delegate.restrictProcessing(userId(request));
    }

    @Override
    public void unrestrictProcessing(GdprSubjectRequest request) {
        delegate.unrestrictProcessing(userId(request));
    }

    @Override
    public boolean isProcessingRestricted(GdprSubjectRequest request) {
        return delegate.isProcessingRestricted(userId(request));
    }

    private String userId(GdprSubjectRequest request) {
        if (request == null) {
            throw new BadRequestException("a body with a userId is required");
        }
        if (auditSubject != null) {
            auditSubject.set(request.userId());
        }
        return request.userId();
    }
}
