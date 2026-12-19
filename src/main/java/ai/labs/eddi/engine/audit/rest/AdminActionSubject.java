/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.rest;

import jakarta.enterprise.context.RequestScoped;

/**
 * The person an administrative request is about, for an endpoint that takes
 * them in the request <em>body</em> instead of the path.
 * <p>
 * {@link AdminActionAuditFilter} never reads a body, so a body-addressed route
 * (the {@code /admin/gdpr-subject} twins) states its subject here and the
 * filter records it where a path route's {@code {userId}} would be:
 * pseudonymised by the ledger, never raw. One instance per request.
 */
@RequestScoped
public class AdminActionSubject {

    private volatile String userId;

    /** Names the person the current request is about; blank is ignored. */
    public void set(String userId) {
        if (userId != null && !userId.isBlank()) {
            this.userId = userId;
        }
    }

    /** The named person, or {@code null}. */
    public String get() {
        return userId;
    }
}
