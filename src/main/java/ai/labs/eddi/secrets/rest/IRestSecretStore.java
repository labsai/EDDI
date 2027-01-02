/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.rest;

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;

/**
 * REST interface for managing secrets in the vault. Secrets are stored
 * encrypted; plaintext values are NEVER returned by any endpoint.
 * <p>
 * Secrets are stored at the <b>tenant level</b> — identified by
 * {@code (tenantId, keyName)}. Which agents may use a secret is governed by its
 * {@code allowedAgents} list, checked when an agent is deployed; these
 * endpoints are where an operator widens or narrows that grant.
 *
 * @author ginccc
 * @since 6.0.0
 */
@Path("/secretstore/secrets")
@Tag(name = "Security / Secrets Vault", description = "Encrypted secret storage and management")
@RolesAllowed("eddi-admin")
public interface IRestSecretStore {

    /**
     * Store or update a secret.
     *
     * @param tenantId
     *            the tenant namespace
     * @param keyName
     *            the secret key name
     * @param body
     *            the request body containing the plaintext value, description, and
     *            optional agent access list
     * @return 201 Created or 200 OK if updated; 400 for an invalid id, an empty
     *         value, a malformed grant, or a create missing a required
     *         {@code allowedAgents}/{@code allowedHosts}; 409 when a create's grant
     *         leaves out a deployed agent that already references the secret
     */
    @PUT
    @Path("/{tenantId}/{keyName}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Store or update a secret",
               description = "Creates or rotates a secret. Under eddi.vault.grant-enforcement=enforce (the default) a create must carry "
                       + "allowedAgents — the agent ids that may use it, or [\"*\"] to grant every agent explicitly; a create without one is a "
                       + "400. The same create must carry allowedHosts — the exact host or host:port entries the secret may be sent to, "
                       + "enforced when a ${vault:…} reference is resolved for an outbound request — or [\"*\"] to allow any host "
                       + "explicitly. A rotation may omit either list and keeps the stored one. sendAsData=true lets an httpcall send the "
                       + "secret as data and not only as the credential of a header or query parameter; omitted it is false on a create and kept on a rotation. A create under enforce whose allowedAgents "
                       + "leaves out an agent already deployed with a reference to the secret (or whose check could not read every "
                       + "deployed agent) is a 409 naming those agents: add them, or undeploy them first. Only with "
                       + "eddi.vault.all-nodes-enforce-grants=true, and every cluster member advertising enforce, is such a create stored "
                       + "instead, its response carrying a 'warning' that names them.")
    Response storeSecret(@PathParam("tenantId") String tenantId, @PathParam("keyName") String keyName, SecretRequest body);

    /**
     * Replace which agents may use an existing secret, <b>without</b> supplying its
     * value.
     * <p>
     * The gap this closes: {@link #storeSecret} is the only other way to write
     * {@code allowedAgents} and it requires the plaintext, which an operator does
     * not have once a key is vaulted. Widening a grant therefore meant recovering
     * the value from a backup or rotating the key — or granting {@code ["*"]} to
     * everything, which is the outcome that made this endpoint necessary.
     * <p>
     * {@code PUT} on a {@code /grant} sub-resource rather than {@code PATCH} on the
     * secret: the body replaces the grant wholesale, which is idempotent, and the
     * sub-resource is what makes the value structurally unreachable from here —
     * there is no field in {@link GrantRequest} that could carry it.
     *
     * @param tenantId
     *            the tenant namespace
     * @param keyName
     *            the secret key name
     * @param dryRun
     *            when true, nothing is written and the response reports what the
     *            change <em>would</em> do. Exists so a UI can show the "these
     *            deployed agents lose access" warning before the operator commits,
     *            rather than after
     * @param body
     *            the replacement grant list and an optional description
     * @return 200 with the new grant plus any deployed agents it strips access
     *         from, 404 if the secret does not exist, 400 on a malformed grant
     *         list, 409 with the current grant when
     *         {@link GrantRequest#expectedAllowedAgents} no longer matches;
     *         {@code hostsWritten} in it tells whether the host list of the same
     *         request is stored already
     */
    @PUT
    @Path("/{tenantId}/{keyName}/grant")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(summary = "Update a secret's agent grant",
               description = "Replaces the secret's allowedAgents list (and optionally its description) without "
                       + "touching the encrypted value — no plaintext is accepted or required. Use [\"*\"] to allow "
                       + "every agent. The response names any deployed agent that references the secret and would no "
                       + "longer be granted it; pass dryRun=true to see that without writing anything. Send the grant you "
                       + "loaded as expectedAllowedAgents to get 409 instead of overwriting a concurrent edit.")
    Response updateGrant(@PathParam("tenantId") String tenantId, @PathParam("keyName") String keyName,
                         @QueryParam("dryRun")
                         @DefaultValue("false") boolean dryRun, GrantRequest body);

    /**
     * Add one agent to a secret's grant, keeping everything already on it.
     * <p>
     * The change every NEW agent that uses a restricted secret needs: a grant lists
     * agent ids, so an agent created after the grant was written is never on it and
     * its first deploy is refused. Unlike {@link #updateGrant}, which replaces the
     * list and therefore needs a read-modify-write in the caller, this appends
     * atomically — two admins granting two agents at once both land.
     * <p>
     * Idempotent: an agent already granted, or a secret open to every agent
     * ({@code ["*"]}), is left as it is and answers {@code changed=false}. It never
     * turns "every agent" into a list. Every real change is written to the audit
     * ledger.
     *
     * @param tenantId
     *            the tenant namespace
     * @param keyName
     *            the secret key name
     * @param agentId
     *            the agent to add
     * @param dryRun
     *            when true, nothing is written; the response shows the grant as it
     *            would be
     * @return 200 with the {@link #updateGrant} response shape plus
     *         {@code changed}; 404 if the secret does not exist; 400 on a malformed
     *         id or a full grant; 409 if concurrent edits kept winning
     */
    @POST
    @Path("/{tenantId}/{keyName}/grant/agents/{agentId}")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(summary = "Add one agent to a secret's grant",
               description = "Appends agentId to the secret's allowedAgents without touching the value or the other entries — "
                       + "what a newly created agent needs before its first deploy when it uses a restricted secret. Idempotent: "
                       + "an agent already granted, or a secret open to every agent, is left unchanged (changed=false). Atomic "
                       + "against concurrent grant edits. Pass dryRun=true to preview. Audited.")
    Response grantAgent(@PathParam("tenantId") String tenantId, @PathParam("keyName") String keyName, @PathParam("agentId") String agentId,
                        @QueryParam("dryRun")
                        @DefaultValue("false") boolean dryRun);

    /**
     * Delete a secret from the vault.
     *
     * @param tenantId
     *            the tenant namespace
     * @param keyName
     *            the secret key name
     * @return 204 No Content
     */
    @DELETE
    @Path("/{tenantId}/{keyName}")
    @Operation(summary = "Delete a secret")
    Response deleteSecret(@PathParam("tenantId") String tenantId, @PathParam("keyName") String keyName);

    /**
     * Get non-sensitive metadata about a secret. Plaintext value is NEVER returned.
     *
     * @param tenantId
     *            the tenant namespace
     * @param keyName
     *            the secret key name
     * @return metadata (tenantId, keyName, timestamps, description, allowedAgents,
     *         allowedHosts); the checksum is withheld
     */
    @GET
    @Path("/{tenantId}/{keyName}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Get secret metadata")
    Response getSecretMetadata(@PathParam("tenantId") String tenantId, @PathParam("keyName") String keyName);

    /**
     * List all secret keys for a given tenant.
     *
     * @param tenantId
     *            the tenant namespace
     * @return a {@link SecretListing} per secret: its metadata without the
     *         checksum, plus {@code unrestrictedDestination}, once a startup scan
     *         has run {@code referencedBy}, and {@code grantUnverified} on a secret
     *         whose grant must be confirmed before it is handed out again
     */
    @GET
    @Path("/{tenantId}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "List all secrets for a tenant")
    Response listSecrets(@PathParam("tenantId") String tenantId);

    /**
     * Confirm the grant of one secret.
     * <p>
     * A secret whose {@code allowedAgents} or {@code allowedHosts} was changed
     * outside EDDI is not handed out (the listing marks it
     * {@code grantUnverified}). After looking at the two lists, an administrator
     * confirms them here and the secret works again with exactly those lists. To
     * change a list instead, use {@code PUT …/grant}. A secret that needs no
     * confirmation is left as it is.
     * <p>
     * Send the lists that were looked at as the body. The grant is then confirmed
     * only if the stored lists still mean the same; if they changed meanwhile the
     * answer is 409 with the lists as they are now, and nothing is confirmed.
     * Without a body, whatever is stored is confirmed.
     *
     * @param shown
     *            optional: the {@code allowedAgents} and {@code allowedHosts} the
     *            caller was shown. An absent agent list reads as "all agents", an
     *            absent host list as "any destination"
     * @return 200 with {@code accepted} (whether anything had to be confirmed) and
     *         the secret's metadata; 404 if it does not exist; 409 with the current
     *         lists when they are not the ones shown, or when nothing can be
     *         confirmed right now (the message says what to do)
     */
    @POST
    @Path("/{tenantId}/{keyName}/grant/accept")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(summary = "Confirm a secret's stored grant",
               description = "For a secret the listing marks grantUnverified: its allowedAgents or allowedHosts were changed outside "
                       + "EDDI, so it is not handed out. Send the two lists you reviewed; they are confirmed only if they are still "
                       + "what is stored (409 with the current lists otherwise).")
    Response acceptStoredGrant(@PathParam("tenantId") String tenantId, @PathParam("keyName") String keyName, GrantShown shown);

    /** The lists an administrator reviewed before confirming a grant. */
    record GrantShown(List<String> allowedAgents, List<String> allowedHosts) {
    }

    /**
     * Confirm the stored grant of every secret that needs it, in every tenant — for
     * after a restore of the secrets from another copy, or a rollback to an EDDI
     * version that did not tag grant lists.
     *
     * @return 200 with {@code accepted}, the secrets that were confirmed and the
     *         lists that now count for each, and {@code unresolved}, the secrets
     *         that needed confirming and were not because a list changed while the
     *         call ran: those are still not handed out
     */
    @POST
    @Path("/admin/accept-stored-grants")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(summary = "Confirm the stored grants of all secrets",
               description = "Confirms allowedAgents and allowedHosts as stored for every secret marked grantUnverified, in every "
                       + "tenant, and returns them with the lists exactly as confirmed. Use after restoring secrets from another "
                       + "copy; review the returned lists. Each secret is confirmed on its own: a call that fails part-way "
                       + "answers 500 and still lists under 'accepted' what it had confirmed; a repeat lists only what it "
                       + "confirms itself.")
    Response acceptStoredGrants();

    /**
     * Health check for the vault.
     *
     * @return 200 with status or 503 if unavailable
     */
    @GET
    @Path("/health")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Vault health check")
    Response healthCheck();

    /**
     * Rotate the Data Encryption Key (DEK) for a specific tenant. Re-encrypts all
     * secrets for the tenant with a newly generated DEK.
     *
     * @param tenantId
     *            the tenant whose DEK to rotate
     * @return 200 with the number of secrets re-encrypted
     */
    @POST
    @Path("/{tenantId}/rotate-dek")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(summary = "Rotate DEK for a tenant", description = "Generates a new Data Encryption Key and re-encrypts all secrets for the tenant. "
            + "This does NOT require a restart — the new DEK is used immediately.")
    Response rotateDek(@PathParam("tenantId") String tenantId);

    /**
     * Rotate the Key Encryption Key (KEK / Master Key). Re-encrypts all tenant DEKs
     * with the new master key. After this call, restart the application with the
     * new master key in the environment.
     *
     * @param body
     *            contains the old and new master keys
     * @return 200 with the number of DEKs re-encrypted
     */
    @POST
    @Path("/admin/rotate-kek")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(summary = "Rotate Master Key (KEK)", description = "Re-encrypts all tenant DEKs with a new master key. "
            + "WARNING: This endpoint transmits master keys in the request body. " + "Ensure TLS is enabled. After a successful rotation, update the "
            + "EDDI_VAULT_MASTER_KEY environment variable and restart the application.")
    Response rotateKek(KekRotationRequest body);

    /**
     * Make this node's master key the vault's master key after the previous one was
     * <b>lost</b>.
     * <p>
     * Every node refuses to wrap a new DEK under any KEK other than the one the
     * vault recorded, which is what keeps a replica on a retired key from stranding
     * a tenant after a rotation — and which, after a lost key, refused every new
     * secret everywhere. This is the explicit decision that ends that: the check is
     * re-announced with this node's key, the system tenant is reset if its DEKs no
     * longer open, so is the keyed-checksum key if it no longer unwraps, and the
     * tenants that still hold unreadable DEKs are listed for {@link #resetTenant}.
     * Refused without {@code confirm=true}.
     *
     * @param confirm
     *            must be {@code true}; the call is destructive to anything sealed
     *            under the lost key
     * @return 200 with {@code tenantsNeedingReset}, {@code systemValuesReset},
     *         {@code checksumKeyReset}, and the grants tagged anew under
     *         {@code accepted} and {@code unresolved} (as
     *         {@link #acceptStoredGrants}), 400 without confirmation
     */
    @POST
    @Path("/admin/adopt-master-key")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(summary = "Adopt the configured master key after the previous one was lost",
               description = "Only for a LOST master key — never during an unfinished KEK rotation, where rotate-kek recovers "
                       + "everything. Re-announces this node's KEK as the vault's, resets the system tenant if its DEKs no "
                       + "longer open, and lists the tenants that still need POST /{tenantId}/reset. When the checksum key was "
                       + "replaced, lists the grants it tagged anew under 'accepted'; review them and restart every other server. "
                       + "Requires confirm=true.")
    Response adoptMasterKey(@QueryParam("confirm")
    @DefaultValue("false") boolean confirm);

    /**
     * Reset the vault for a specific tenant. Deletes ALL secrets and the DEK for
     * the tenant, allowing the vault to start fresh with the current master key.
     * <p>
     * This is a destructive operation — all encrypted secrets for the tenant will
     * be permanently deleted. Use this when the master key has changed and the old
     * key is not available.
     *
     * Refused without {@code confirm=true}, like {@link #adoptMasterKey}: one
     * mistyped or replayed request would otherwise destroy every secret of the
     * tenant with no way back.
     *
     * @param tenantId
     *            the tenant to reset
     * @param confirm
     *            must be {@code true}
     * @return 200 with details of what was deleted, 400 without confirmation
     */
    @POST
    @Path("/{tenantId}/reset")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(summary = "Reset vault for a tenant",
               description = "Deletes ALL secrets and the Data Encryption Key for the tenant. "
                       + "Use this when the master key has changed and recovery is not possible. "
                       + "WARNING: This permanently destroys all encrypted secrets for the tenant. Requires confirm=true.")
    Response resetTenant(@PathParam("tenantId") String tenantId, @QueryParam("confirm")
    @DefaultValue("false") boolean confirm);

    /**
     * Request body for storing a secret. Includes the plaintext value, an optional
     * description, and an optional allowed-agents list.
     *
     * @param value
     *            the plaintext secret value
     * @param description
     *            human-readable description (nullable — omitted on an update, the
     *            stored description is kept)
     * @param allowedAgents
     *            list of agent IDs, or ["*"] for all. On an update it may be
     *            omitted: the stored grant is kept, so rotating a value never
     *            widens a narrowed grant. On a create it is <b>required</b> under
     *            {@code eddi.vault.grant-enforcement=enforce} (the default) — an
     *            omitted list is a 400, never a silent {@code ["*"]}; under
     *            {@code warn} and {@code off} an omitted list still defaults to the
     *            wildcard
     * @param allowedHosts
     *            the exact {@code host} or {@code host:port} entries this secret
     *            may be sent to, enforced where a {@code ${vault:…}} reference is
     *            resolved for an outbound request, or {@code ["*"]} for any host.
     *            On a create it is <b>required</b> under
     *            {@code eddi.vault.grant-enforcement=enforce}, and {@code []} is
     *            refused there; under {@code warn} and {@code off} an omitted list
     *            leaves the secret unrestricted. Omitted on an update the stored
     *            list is kept; {@code []} or {@code ["*"]} removes a restriction
     * @param sendAsData
     *            whether an httpcall may send the secret as data (body, path, other
     *            fields) and not only as the credential of a header or query
     *            parameter ({@code eddi.vault.data-placement}). Omitted on a create
     *            it is {@code false}; omitted on an update the stored permission is
     *            kept
     */
    record SecretRequest(String value, String description, List<String> allowedAgents, List<String> allowedHosts, Boolean sendAsData) {

        /** A request that says nothing about sending the secret as data. */
        public SecretRequest(String value, String description, List<String> allowedAgents, List<String> allowedHosts) {
            this(value, description, allowedAgents, allowedHosts, null);
        }

        /** A request without a destination allow-list. */
        public SecretRequest(String value, String description, List<String> allowedAgents) {
            this(value, description, allowedAgents, null, null);
        }
    }

    /**
     * Request body for {@link #updateGrant}. Note what is <em>not</em> here: there
     * is no value field, so this request cannot express a change to the secret
     * itself.
     *
     * @param allowedAgents
     *            the replacement grant list. <b>Required</b> — unlike
     *            {@link SecretRequest}, an omitted list is rejected rather than
     *            defaulting to {@code ["*"]}. On a create, defaulting to the
     *            wildcard is a convenience; on an edit it would silently open a
     *            narrowed secret to every agent because a field was left out of a
     *            JSON body. An empty list is rejected for the same reason: it means
     *            "every agent" everywhere else. Send {@code ["*"]} to mean all
     *            agents
     * @param description
     *            the new description, or {@code null} to leave it as it is. An
     *            empty string clears it
     * @param expectedAllowedAgents
     *            optional precondition: the grant the editor loaded. When present
     *            the update is applied only if the secret's grant is still that
     *            list (compared as a set; every spelling of the wildcard is equal),
     *            and answered with 409 and the current grant otherwise — so two
     *            operators editing at once cannot silently undo each other.
     *            Omitted, the update is unconditional, as it always was
     * @param allowedHosts
     *            optional: the replacement destination allow-list (exact
     *            {@code host} or {@code host:port} entries). {@code null} leaves it
     *            as it is; {@code []} or {@code ["*"]} removes the restriction.
     *            Like the grant, it needs no secret value — which is the point: the
     *            plaintext is gone by the time a host has to be added
     * @param expectedAllowedHosts
     *            the host list the editor loaded. When present together with
     *            {@code allowedHosts}, the host list is written only if the stored
     *            one is still that list (as a set; absent and empty are equal), and
     *            the answer is 409 with the current list otherwise. Without it the
     *            host list is written unconditionally
     * @param sendAsData
     *            optional: {@code true} lets an httpcall send the secret as data,
     *            {@code false} takes that away, {@code null} leaves it as it is.
     *            Whoever may write an httpcall that uses the secret can then have
     *            an allowed host hand it back in another spelling and read it
     */
    record GrantRequest(List<String> allowedAgents, String description, List<String> expectedAllowedAgents, List<String> allowedHosts,
            List<String> expectedAllowedHosts, Boolean sendAsData) {

        /** A grant update that leaves the send-as-data permission as it is. */
        public GrantRequest(List<String> allowedAgents, String description, List<String> expectedAllowedAgents, List<String> allowedHosts,
                List<String> expectedAllowedHosts) {
            this(allowedAgents, description, expectedAllowedAgents, allowedHosts, expectedAllowedHosts, null);
        }

        /** A grant update whose host list, if any, is written unconditionally. */
        public GrantRequest(List<String> allowedAgents, String description, List<String> expectedAllowedAgents, List<String> allowedHosts) {
            this(allowedAgents, description, expectedAllowedAgents, allowedHosts, null, null);
        }

        /** An unconditional grant update. */
        public GrantRequest(List<String> allowedAgents, String description) {
            this(allowedAgents, description, null, null, null, null);
        }

        /** A grant update without a change to the allowed hosts. */
        public GrantRequest(List<String> allowedAgents, String description, List<String> expectedAllowedAgents) {
            this(allowedAgents, description, expectedAllowedAgents, null, null, null);
        }
    }

    /**
     * Request body for KEK rotation.
     *
     * @param oldMasterKey
     *            the current master key
     * @param newMasterKey
     *            the new master key to rotate to
     */
    record KekRotationRequest(String oldMasterKey, String newMasterKey) {
    }
}
