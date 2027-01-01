/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs;

import ai.labs.eddi.configs.changes.ConfigChangeHistory;
import ai.labs.eddi.configs.changes.ConfigChangeView;
import ai.labs.eddi.datastore.IResourceStore;
import io.quarkus.security.ForbiddenException;
import jakarta.annotation.security.RolesAllowed;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.List;

import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;

/**
 * Version-resolution mixin for the configuration stores.
 * <p>
 * It has no {@code @Path} of its own, so it is never an addressable resource —
 * its default methods only become endpoints through a {@code @Path}-bearing
 * sub-interface. <strong>The endpoint methods carry their own
 * {@code @RolesAllowed}</strong>, the authoring tier every configuration store
 * declares at class level: Quarkus resolves a class-level security annotation
 * from the type that <em>declares</em> the method, and for these default
 * methods that is this mixin, not the store interface. Without it they carried
 * no check at all — any token reached {@code …/{id}/currentversion} on every
 * store — and under {@code quarkus.security.jaxrs.deny-unannotated-endpoints}
 * nobody did. The type itself stays unannotated: guard new stores at the store
 * interface, not here.
 *
 * @author ginccc
 */
public interface IRestVersionInfo {
    String versionQueryParam = "?version=";

    /**
     * Text of the {@code force} parameter of the delete endpoints the in-use guard
     * protects.
     */
    String FORCE_DESCRIPTION = "Delete although it is in use. Without it (default false) a workflow that a current or deployed agent "
            + "version lists, or a configuration that a workflow uses (directly, or through an older workflow version a current or "
            + "deployed agent pins), is refused with 409 and code RESOURCE_IN_USE, and a delete whose in-use check could not run is "
            + "refused with 503 and code IN_USE_CHECK_FAILED. Agents using it then fail to deploy or answer.";

    @POST
    @Path("/{id}/currentversion")
    @RolesAllowed({"eddi-admin", "eddi-editor"})
    @Operation(description = "Redirect to latest version.")
    @APIResponse(responseCode = "303", description = "Redirect to latest resource version")
    @APIResponse(responseCode = "404", description = "Resource not found")
    default Response redirectToLatestVersion(@PathParam("id") String id) {
        requireCurrentVersionAccess(id);
        try {
            IResourceStore.IResourceId currentResourceId = getCurrentResourceId(id);
            String path = URI.create(getResourceURI()).getPath();
            return Response.seeOther(URI.create(path + id + versionQueryParam + currentResourceId.getVersion())).build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    @GET
    @Path("/{id}/currentversion")
    @RolesAllowed({"eddi-admin", "eddi-editor"})
    @Produces(MediaType.TEXT_PLAIN)
    @Operation(description = "Get current version of this resource.")
    default Integer getCurrentVersion(@PathParam("id") String id) {
        requireCurrentVersionAccess(id);
        try {
            IResourceStore.IResourceId currentResourceId = getCurrentResourceId(id);
            return currentResourceId.getVersion();
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * Who changed this resource, when, how and why, newest first. The caller must
     * be able to VIEW the resource; what a row shows depends on their level, see
     * {@link ConfigChangeHistory}. Rows outlive the resource, so a deleted one
     * still answers. Not usable through a REST client proxy, which runs a default
     * method in its own process; nothing in EDDI reads the history over the
     * loopback.
     */
    @GET
    @Path("/{id}/changes")
    @RolesAllowed({"eddi-admin", "eddi-editor"})
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read the change history of this resource, newest first: version, author, origin, date and reason. "
            + "The reason and further details need edit access. Versions written before EDDI 6.8 have no entry. Once a deleted "
            + "resource's descriptor is purged and workspaces are enforced, only an administrator reads the entries; others get "
            + "an empty list, or 403 under admin-only legacy visibility.")
    default List<ConfigChangeView> readChanges(@PathParam("id") String id,
                                               @Parameter(description = "Page number, from 0.")
                                               @QueryParam("index")
                                               @DefaultValue("0") Integer index,
                                               @Parameter(description = "Entries per page, 20 when omitted.")
                                               @QueryParam("limit") Integer limit) {
        return ConfigChangeHistory.current().read(getResourceURI(), id, index, limit);
    }

    String getResourceURI();

    /**
     * The per-resource check the two {@code currentversion} endpoints run before
     * resolving {@code id}: the caller must be able to VIEW the resource, exactly
     * as for reading it. The role check above says only that the caller is an
     * author; without this an editor could probe any known id — learning whether it
     * exists and how often it was edited — in a workspace they cannot read.
     * <p>
     * Every store implements it by delegating to its
     * {@code RestVersionInfo#requireViewAccess}. The default refuses, so a store
     * that forgets fails closed rather than open. Not an endpoint (no HTTP method),
     * and deliberately separate from {@link #getCurrentResourceId}, which
     * in-process engine code calls as a trusted resolver and must stay unguarded.
     */
    default void requireCurrentVersionAccess(String id) {
        throw new ForbiddenException("Access denied: this store does not define how its version info is authorized");
    }

    default IResourceStore.IResourceId getCurrentResourceId(String id) throws IResourceStore.ResourceNotFoundException {
        throw new IllegalStateException("Method getCurrentVersion of interface IRestVersionInfo needs to be implemented");
    }
}
