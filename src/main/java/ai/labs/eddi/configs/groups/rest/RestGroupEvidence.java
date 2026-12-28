/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.rest;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IRestGroupEvidence;
import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.groups.evidence.EvidenceService;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.Actor;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.ClaimPatch;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.Result;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.quarkus.security.ForbiddenException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * REST implementation for {@link IRestGroupEvidence}: the group's access rules,
 * then {@link EvidenceService}. A sheet id of another group answers 404.
 */
@ApplicationScoped
@OrgBound
public class RestGroupEvidence implements IRestGroupEvidence {

    private static final Logger LOG = Logger.getLogger(RestGroupEvidence.class);

    private final EvidenceService service;
    private final IAgentGroupStore groupStore;
    private final ResourceAccessGuard accessGuard;

    @Inject
    public RestGroupEvidence(EvidenceService service, IAgentGroupStore groupStore, ResourceAccessGuard accessGuard) {
        this.service = service;
        this.groupStore = groupStore;
        this.accessGuard = accessGuard;
    }

    @Override
    public Response listSheets(String groupId) {
        return guarded(groupId, AccessLevel.VIEW, () -> {
            var result = service.list(groupId);
            return result.ok() ? Response.ok(result.value().own()).build() : problem(result.status(), result.message());
        });
    }

    @Override
    public Response readSheet(String groupId, String sheetId) {
        return guarded(groupId, AccessLevel.VIEW, () -> answer(service.readOwned(groupId, sheetId)));
    }

    @Override
    public Response deleteSheet(String groupId, String sheetId) {
        return guarded(groupId, AccessLevel.EDIT, () -> {
            var result = service.delete(groupId, sheetId);
            return result.ok() ? Response.noContent().build() : problem(result.status(), result.message());
        });
    }

    @Override
    public Response setClaimStatus(String groupId, String sheetId, String claimId, ClaimStatusRequest request) {
        if (request == null || request.status() == null || request.status().isBlank()) {
            return problem(EvidenceService.Status.INVALID, "status is required");
        }
        return guarded(groupId, AccessLevel.EDIT, () -> {
            var result = service.updateClaim(groupId, sheetId, claimId, request.expectedVersion(),
                    new ClaimPatch(null, request.status(), null, request.note()), Actor.NONE);
            return result.ok()
                    ? Response.ok(new ClaimStatusResult(result.value(), result.ownWork())).build()
                    : problem(result.status(), result.message());
        });
    }

    private Response guarded(String groupId, AccessLevel level, Supplier<Response> action) {
        try {
            if (groupStore.getCurrentResourceId(groupId) == null) {
                return problem(EvidenceService.Status.NOT_FOUND, "Group not found.");
            }
            accessGuard.requireAccess(groupId, level, "group");
            return action.get();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return problem(EvidenceService.Status.NOT_FOUND, "Group not found.");
        } catch (ForbiddenException e) {
            // the access guard's denial is a 403, not a failure of this endpoint
            throw e;
        } catch (Exception e) {
            LOG.errorf(e, "Evidence request for group %s failed", sanitize(groupId));
            return Response.serverError().build();
        }
    }

    private static Response answer(Result<EvidenceSheet> result) {
        return result.ok() ? Response.ok(result.value()).build() : problem(result.status(), result.message());
    }

    private static Response problem(EvidenceService.Status status, String message) {
        Response.Status http = switch (status) {
            case NOT_FOUND -> Response.Status.NOT_FOUND;
            case STALE, CONFLICT, CLOSED, CAPPED -> Response.Status.CONFLICT;
            case UNAVAILABLE -> Response.Status.SERVICE_UNAVAILABLE;
            default -> Response.Status.BAD_REQUEST;
        };
        return Response.status(http).entity(Map.of("error", message)).build();
    }
}
