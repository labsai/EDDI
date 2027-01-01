/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.rest;

import ai.labs.eddi.configs.properties.IRestOwnUserMemory;
import ai.labs.eddi.configs.properties.IRestUserMemoryStore;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.OwnershipValidator;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.core.Response;

import java.util.List;

/**
 * Resolves the caller's principal and delegates to {@link RestUserMemoryStore},
 * so the ownership check, the store calls and the error mapping are the path
 * routes' own.
 */
@ApplicationScoped
@OrgBound
public class RestOwnUserMemory implements IRestOwnUserMemory {

    private final IRestUserMemoryStore delegate;
    private final SecurityIdentity identity;

    @Inject
    public RestOwnUserMemory(RestUserMemoryStore delegate, SecurityIdentity identity) {
        this.delegate = delegate;
        this.identity = identity;
    }

    @Override
    public List<UserMemoryEntry> getOwnMemories() {
        return delegate.getAllMemories(callerId());
    }

    @Override
    public Response deleteAllOwnMemories() {
        return delegate.deleteAllForUser(callerId());
    }

    /**
     * The caller's principal name. A caller with none (anonymous, which only
     * happens with authorization off, or a nameless identity) has no memories of
     * their own to address: 401 rather than a guess at whose they are.
     */
    private String callerId() {
        String id = OwnershipValidator.principalName(identity);
        if (id == null || identity.isAnonymous()) {
            throw new NotAuthorizedException("Bearer");
        }
        return id;
    }
}
