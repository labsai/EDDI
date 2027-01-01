/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy.rest;

import ai.labs.eddi.engine.tenancy.model.TenantQuota;
import ai.labs.eddi.engine.tenancy.model.TenantQuotaUpdate;
import ai.labs.eddi.engine.tenancy.model.UsageSnapshot;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;

/**
 * REST API for tenant quota management.
 */
@Path("/administration/quotas")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Security / Tenant Quotas", description = "Per-tenant rate limits and usage metering")
@RolesAllowed("eddi-admin")
public interface IRestTenantQuota {

    /**
     * List all configured tenant quotas.
     */
    @GET
    List<TenantQuota> listQuotas();

    /**
     * Get quota configuration for a specific tenant.
     */
    @GET
    @Path("/{tenantId}")
    TenantQuota getQuota(@PathParam("tenantId") String tenantId);

    /**
     * Create or replace the quota configuration of a tenant. Every limit and
     * {@code enabled} are required (-1 = unlimited); a body that leaves one out is
     * refused with 400 naming it.
     */
    @PUT
    @Path("/{tenantId}")
    Response updateQuota(@PathParam("tenantId") String tenantId, TenantQuotaUpdate quota);

    /**
     * Get current usage counters for a tenant.
     */
    @GET
    @Path("/{tenantId}/usage")
    UsageSnapshot getUsage(@PathParam("tenantId") String tenantId);

    /**
     * Reset usage counters for a tenant.
     */
    @POST
    @Path("/{tenantId}/usage/reset")
    Response resetUsage(@PathParam("tenantId") String tenantId);
}
