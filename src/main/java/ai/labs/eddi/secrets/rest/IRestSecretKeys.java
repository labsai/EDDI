/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.rest;

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * The names of the deployment's vault keys, for the people who build agents.
 * <p>
 * Managing secrets stays with {@code eddi-admin} ({@link IRestSecretStore}). An
 * editor may already use a shared key by writing <code>${vault:name}</code>, so
 * the only thing missing was a way to learn the name. This is a separate
 * resource, not a widened method on the store, so that nothing the store
 * returns can reach an editor by accident.
 * <p>
 * There is deliberately no tenant parameter: a space's own secrets are listed
 * to its members by the space endpoints, and must not be listed here.
 */
@Path("/secretstore/keys")
@Tag(name = "Security / Secrets Vault", description = "Encrypted secret storage and management")
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestSecretKeys {

    /**
     * @param agentId
     *            the agent the key is meant for, if it exists already: a key
     *            granted to it is then available. Ignored when the caller may not
     *            edit it
     * @return 200 with a {@link SecretKeyView.Listing}, 503 without a vault
     */
    @GET
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "List the vault keys an agent author can use",
               description = "Key names of the shared vault with a state: AVAILABLE, AGENT_NOT_GRANTED (an administrator has to grant the "
                       + "agent) or NO_HOST_LIMIT (an administrator should limit its hosts first). Never returns values, agent lists or "
                       + "host lists. Keys EDDI created for its own use are left out, and with workspaces enforced so are locked ones for "
                       + "non-administrators; incomplete is then true.")
    Response listKeys(@QueryParam("agentId") String agentId);
}
