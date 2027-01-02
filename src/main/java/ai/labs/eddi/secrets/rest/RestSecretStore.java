/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.rest;

import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.modules.apicalls.impl.ApiCallVaultPlacementGuard;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.UnrestrictedSecretsCheck;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.secrets.VaultGrantImpactAnalyzer;
import ai.labs.eddi.secrets.VaultGrantRequests;
import ai.labs.eddi.secrets.VaultGrantService;
import ai.labs.eddi.secrets.VaultDataPlacement;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.impl.VaultSecretProvider;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import io.quarkus.arc.ClientProxy;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * REST implementation for the Secrets Vault API. All endpoints require
 * authentication (handled by Keycloak). Plaintext secret values are NEVER
 * returned — only accepted via PUT.
 * <p>
 * Secrets are scoped at the <b>tenant level</b>. The {@code agentId} has been
 * removed from paths — it was impractical to duplicate shared secrets (like API
 * keys) across every agent.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@OrgBound
public class RestSecretStore implements IRestSecretStore {

    private static final Logger LOGGER = Logger.getLogger(RestSecretStore.class);
    private static final Pattern VALID_ID = Pattern.compile("[a-zA-Z0-9._\\-]{1,128}");

    /** See {@link VaultGrantRequests#MAX_ALLOWED_AGENTS}. */
    private static final int MAX_ALLOWED_AGENTS = VaultGrantRequests.MAX_ALLOWED_AGENTS;

    /**
     * Appended to the adopt-master-key answer when the checksum key was replaced:
     * the GDPR erasure tombstone key is derived from it.
     */
    static final String ERASURE_KEY_RESET_NOTE = "The keyed-checksum key was replaced, and the GDPR erasure tombstone key is derived "
            + "from it: guarded writes, erasures and permanent conversation deletes now fail closed until the stored "
            + "'tombstone-key-check' row is resolved (see the GDPR guide, 'The tombstone key').";

    /** Likewise: the replaced key may still be in another server's memory. */
    static final String RESTART_OTHERS_NOTE = "The grants under 'accepted' were tagged anew as they are stored: review their allowedAgents "
            + "and allowedHosts. Restart every other EDDI server now: one that still holds the replaced key in memory cannot check these "
            + "secrets, and what is stored or edited through it is refused here until you confirm it. From now on a list that is changed outside "
            + "EDDI is refused, also if the upgrade period had not ended.";

    private final ISecretProvider secretProvider;
    private final SecretResolver secretResolver;
    private final VaultGrantImpactAnalyzer grantImpactAnalyzer;
    /**
     * Decides whether a create may omit its grant — see
     * {@link VaultGrantRequests#requireGrantOnCreate}.
     */
    private final VaultGrantGate.Mode grantEnforcement;

    /**
     * Field-injected so the existing constructor (and its tests) keep their
     * signature. The append endpoint answers 503 without it.
     */
    @Inject
    VaultGrantService grantService;

    /** The caller, recorded as the actor of a grant decision; null in tests. */
    @Inject
    SecurityIdentity identity;

    /**
     * The startup scan for referenced secrets without a destination allow-list (H1
     * residual of the 2026-10-17 review); null in tests, which leaves
     * {@code referencedBy} out of the listing.
     */
    @Inject
    UnrestrictedSecretsCheck unrestrictedSecretsCheck;

    /**
     * Names the httpcalls a grant edit cuts off because the secret may no longer be
     * sent as data; null in tests built by hand, where none is named.
     */
    @Inject
    ApiCallVaultPlacementGuard apiCallPlacementGuard;

    @Inject
    public RestSecretStore(ISecretProvider secretProvider, SecretResolver secretResolver, VaultGrantImpactAnalyzer grantImpactAnalyzer,
            @ConfigProperty(name = "eddi.vault.grant-enforcement", defaultValue = VaultGrantGate.DEFAULT_MODE_NAME) String grantEnforcement) {
        this(secretProvider, secretResolver, grantImpactAnalyzer, VaultGrantGate.Mode.parseStrict(grantEnforcement));
    }

    /**
     * The shipped mode, {@code enforce}. For the tests that construct the store
     * directly: a test that omits the mode gets the strict one, never a quieter
     * one.
     */
    RestSecretStore(ISecretProvider secretProvider, SecretResolver secretResolver, VaultGrantImpactAnalyzer grantImpactAnalyzer) {
        this(secretProvider, secretResolver, grantImpactAnalyzer, VaultGrantGate.Mode.ENFORCE);
    }

    RestSecretStore(ISecretProvider secretProvider, SecretResolver secretResolver, VaultGrantImpactAnalyzer grantImpactAnalyzer,
            VaultGrantGate.Mode grantEnforcement) {
        this.secretProvider = secretProvider;
        this.secretResolver = secretResolver;
        this.grantImpactAnalyzer = grantImpactAnalyzer;
        this.grantEnforcement = grantEnforcement;
    }

    /**
     * Check if the vault is unavailable and return an actionable 503 response.
     */
    private Optional<Response> vaultUnavailableResponse() {
        if (!secretProvider.isAvailable()) {
            return Optional.of(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(Map.of("error", "Secrets Vault is not configured", "reason", "The EDDI_VAULT_MASTER_KEY environment variable is not set.",
                            "action",
                            "Set the EDDI_VAULT_MASTER_KEY environment variable and restart EDDI. "
                                    + "For local development, use: set EDDI_VAULT_MASTER_KEY=any-passphrase-at-least-8-chars",
                            "docs", "https://docs.labs.ai/secrets-vault"))
                    .build());
        }
        return Optional.empty();
    }

    /**
     * Validate that a path parameter is safe (alphanumeric + dots, hyphens,
     * underscores). Prevents path traversal and injection attacks.
     */
    private static void validateId(String id, String paramName) {
        if (id == null || !VALID_ID.matcher(id).matches()) {
            throw new IllegalArgumentException(paramName + " must match [a-zA-Z0-9._-]{1,128}, got: " + id);
        }
    }

    @Override
    public Response storeSecret(String tenantId, String keyName, SecretRequest body) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        try {
            validateId(tenantId, "tenantId");
            validateId(keyName, "keyName");
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }
        if (AutoVaultedSecrets.isReservedName(keyName)) {
            // GDPR erasure deletes a user's auto-vaulted slots by name, so a manual key
            // in that shape would be erased with them.
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "keyName '" + keyName + "' has the reserved shape of an auto-vaulted conversation secret "
                            + "(<agentId>.u<16 hex>.<12 hex>.<name>). Choose another name."))
                    .build();
        }
        if (body == null || body.value() == null || body.value().isBlank()) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", "Secret value must not be empty")).build();
        }
        List<String> allowedAgents;
        List<String> allowedHosts;
        try {
            // A list that IS present is held to the grant endpoint's rules whatever the
            // mode: a malformed id or an empty list is wrong in every mode.
            allowedAgents = VaultGrantRequests.validatedGrant(body.allowedAgents());
            allowedHosts = VaultHostAllowlist.requestedHosts(body.allowedHosts());
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }

        // Whether this request took sendAsData away, and whether the ledger has it.
        boolean withdrawn = false;
        boolean withdrawalRecorded = true;
        try {
            var ref = new SecretReference(tenantId, keyName);
            String createWarning = null;

            // Null when it does not exist yet (for the HTTP status).
            SecretMetadata before;
            try {
                // As stored: storing a new value must stay possible for a secret whose
                // grant awaits confirmation.
                before = secretProvider.getStoredMetadata(ref);
            } catch (ISecretProvider.SecretNotFoundException e) {
                before = null;
            }
            boolean exists = before != null;
            boolean defaultsGrant = false;

            if (!exists) {
                try {
                    VaultGrantRequests.requireGrantOnCreate(grantEnforcement, allowedAgents);
                    VaultGrantRequests.requireHostsOnCreate(grantEnforcement, body.allowedHosts());
                } catch (IllegalArgumentException e) {
                    return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
                }
                if (allowedAgents == null) {
                    // warn / off: the convenience those modes opted into, stated here rather
                    // than left to a persistence default.
                    defaultsGrant = true;
                    allowedAgents = List.of(SecretMetadata.WILDCARD_AGENT);
                }
                // Agents deployed while this secret was absent were never checked against
                // its grant. Under enforce the create is refused (409) unless every node is
                // known to enforce grants at resolution; then it is stored with a warning.
                // This endpoint is for administrators, who may see every agent.
                var check = grantImpactAnalyzer.checkCreate(ref, allowedAgents, grantEnforcement, agentId -> true);
                if (check.refused()) {
                    return Response.status(Response.Status.CONFLICT).entity(Map.of("error", check.message())).build();
                }
                createWarning = check.message();
            }

            // A list that is not sent stays as it is, so only a sent one is an edit.
            // The defaulted wildcard is not a list that was sent.
            List<String> sentAgents = defaultsGrant ? null : allowedAgents;
            boolean sendsLists = sentAgents != null || allowedHosts != null;
            boolean recorded = true;
            if (exists && Boolean.FALSE.equals(body.sendAsData())) {
                // Taken away before the new value is stored, so that value is never
                // there with a permission this request withdraws.
                withdrawalRecorded = writeSendAsData(ref, false).recorded();
                withdrawn = true;
                recorded = withdrawalRecorded;
            }
            ISecretProvider.GrantWrite write;
            try {
                // A default for a new secret only: a concurrent create may have stored
                // this one since the read above, and its grant stays.
                write = defaultsGrant
                        ? secretProvider.storeGrantingAllOnCreate(ref, body.value(), body.description(), allowedHosts)
                        : secretProvider.store(ref, body.value(), body.description(), allowedAgents, allowedHosts);
            } catch (ISecretProvider.WriteOutcomeUnknownException e) {
                // It may be stored: neither the old value nor the old lists may stay cached.
                evictAfterFailure(ref, true, e);
                if (sendsLists && e.isUpdate()) {
                    recordAttemptedGrantEdit(ref, sentAgents, allowedHosts);
                }
                throw e;
            }
            // Always invalidate: on update, the SecretResolver cache has stale plaintext.
            // On new creation, the ChatModelRegistry may have cached a model that was
            // built with the unresolved vault reference as a literal string (failed
            // resolution).
            // Recorded by what the write replaced, not by the read above: the secret may
            // have been created in between.
            recorded &= evictThenRecord(() -> secretResolver.invalidateCache(ref),
                    () -> !sendsLists || write.before() == null || recordGrantEdit(write));

            var responseRef = new LinkedHashMap<String, Object>();
            responseRef.put("reference", ref.toReferenceString());
            responseRef.put("tenantId", tenantId);
            responseRef.put("keyName", keyName);
            if (createWarning != null) {
                responseRef.put("warning", createWarning);
            }
            if (Boolean.TRUE.equals(body.sendAsData())) {
                // Given last, to a secret that is stored. Without it the secret is merely
                // tighter than asked for, so a failure is a warning and not an error that
                // reads as "nothing was stored".
                try {
                    recorded &= writeSendAsData(ref, true).recorded();
                } catch (ISecretProvider.SecretNotFoundException | ISecretProvider.SecretProviderException e) {
                    LOGGER.error("Stored secret " + sanitize(tenantId) + "/" + sanitize(keyName) + ", but not its sendAsData permission", e);
                    responseRef.merge("warning", "The secret was stored, but sendAsData could not be set. Send it again with PUT "
                            + "/secretstore/secrets/" + tenantId + "/" + keyName + "/grant.", (first, second) -> first + " " + second);
                }
            }
            addAuditWarning(responseRef, recorded);

            // By what the write replaced: of concurrent creates, only the one that
            // inserted the secret created it.
            if (write.before() != null) {
                return Response.ok(responseRef).build();
            } else {
                return Response.status(Response.Status.CREATED).entity(responseRef).build();
            }
        } catch (ISecretProvider.SecretNotFoundException e) {
            // Deleted between the read above and the withdrawal of sendAsData.
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", "The secret was deleted while this request ran; nothing was stored. Send it again to create it anew."))
                    .build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to store secret: " + sanitize(tenantId) + "/" + sanitize(keyName), e);
            var failed = new LinkedHashMap<String, Object>();
            failed.put("error", "Failed to store secret");
            if (withdrawn) {
                failed.put("sendAsDataWithdrawn", true);
            }
            addAuditWarning(failed, withdrawalRecorded);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(failed).build();
        }
    }

    @Override
    public Response updateGrant(String tenantId, String keyName, boolean dryRun, GrantRequest body) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        try {
            validateId(tenantId, "tenantId");
            validateId(keyName, "keyName");
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }

        List<String> requested;
        List<String> allowedHosts;
        try {
            requested = validatedGrant(body);
            validateExpectedGrant(body.expectedAllowedAgents());
            // ["*"] reads as [] here, the clear it already was on this endpoint, so the
            // spelling a create requires is accepted on an edit too.
            allowedHosts = VaultHostAllowlist.requestedHosts(body.allowedHosts());
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }

        var ref = new SecretReference(tenantId, keyName);
        // Canonicalised before the impact analysis, not after, so the warning is
        // computed against exactly the list that will be stored.
        List<String> grant = SecretMetadata.canonicalGrant(requested);
        // Out here for the error answers: an edit can stop after its first write.
        ISecretProvider.GrantWrite hostsWrite = null;
        SendAsDataWrite withdrawn = null;
        boolean sendAsDataFailed = false;
        boolean recorded = true;

        try {
            // Read first, so a dry run 404s on an unknown key exactly as a real write
            // does — a preview that succeeds where the write would fail is worse than
            // no preview.
            // As stored, not as verified: replacing a grant that is not believed is how an
            // administrator repairs it, so the edit must not be refused for that reason.
            SecretMetadata before = secretProvider.getStoredMetadata(ref);
            boolean wasSendableAsData = VaultDataPlacement.isSendable(before);

            var impact = grantImpactAnalyzer.agentsLosingAccess(ref, grant);

            List<String> expected = body.expectedAllowedAgents();
            SecretMetadata after;
            if (dryRun) {
                // A dry run answers the precondition too, so a preview never promises a
                // write that would then be refused.
                if (expected != null && !SecretMetadata.sameGrant(before.allowedAgents(), expected)) {
                    return grantConflictResponse(ref, before.allowedAgents());
                }
                if (allowedHosts != null && body.expectedAllowedHosts() != null
                        && !sameHosts(before.allowedHosts(), body.expectedAllowedHosts())) {
                    throw new ISecretProvider.HostsConflictException("changed", before.allowedHosts());
                }
                // The projection the write would produce, built here rather than by
                // calling the provider with a flag: a dry run that goes near the write
                // path is a dry run that can one day stop being dry.
                after = new SecretMetadata(before.tenantId(), before.keyName(), before.createdAt(), before.lastAccessedAt(),
                        before.lastRotatedAt(), before.checksum(), body.description() != null ? body.description() : before.description(),
                        grant, allowedHosts != null ? allowedHosts : before.allowedHosts(),
                        body.sendAsData() != null ? body.sendAsData() : before.sendAsData());
            } else {
                if (expected != null && (allowedHosts != null || body.sendAsData() != null)
                        && !SecretMetadata.sameGrant(before.allowedAgents(), expected)) {
                    // A stale request is refused BEFORE the host list is written. The
                    // precondition is checked atomically only by the grant write below, so
                    // a request carrying hosts used to commit them first and then answer
                    // 409 "nothing was written" — a stale edit that could still widen or
                    // clear where the key may go. A concurrent edit landing between this
                    // read and the grant write is still refused there, after the hosts.
                    return grantConflictResponse(ref, before.allowedAgents());
                }
                if (Boolean.FALSE.equals(body.sendAsData())) {
                    // The tighter state first, as with the host list below: whatever else
                    // fails, the permission is gone. true is written last, for the same
                    // reason.
                    withdrawn = writeSendAsData(ref, false);
                    recorded = withdrawn.recorded();
                }
                List<String> expectedHosts = allowedHosts == null ? null : body.expectedAllowedHosts();
                ISecretProvider.GrantWrite grantWrite = null;
                Throwable failure = null;
                try {
                    if (allowedHosts != null) {
                        // Two independent writes, the host list FIRST. The precondition below
                        // does not cover the hosts, and if the second write fails the row must
                        // be left in its tighter state: a narrowed host list without the
                        // widened grant is safe, a widened grant without the narrowed host
                        // list is not.
                        // Conditional on the list the editor loaded, when it says which: a
                        // request that sends the hosts back unchanged must not restore one
                        // that was removed meanwhile.
                        hostsWrite = expectedHosts == null
                                ? secretProvider.updateAllowedHosts(ref, allowedHosts)
                                : secretProvider.updateAllowedHosts(ref, allowedHosts, expectedHosts);
                    }
                    grantWrite = expected == null
                            ? secretProvider.updateGrant(ref, grant, body.description())
                            : secretProvider.updateGrant(ref, grant, body.description(), expected);
                } catch (Throwable e) {
                    failure = e;
                    throw e;
                } finally {
                    // Whatever ended the edit: what it stored, or may have stored, leaves
                    // the caches first and goes to the ledger then.
                    var writes = Stream.of(hostsWrite, grantWrite).filter(Objects::nonNull).toList();
                    Throwable failed = failure;
                    boolean hostsFailed = allowedHosts != null && hostsWrite == null;
                    boolean hostsStored = hostsWrite != null;
                    recorded &= evictThenRecord(() -> evictAfterGrantEdit(ref, hostsStored, hostsFailed, failed), () -> {
                        boolean all = true;
                        for (var write : writes) {
                            all &= recordGrantEdit(write);
                        }
                        if (failed instanceof ISecretProvider.WriteOutcomeUnknownException) {
                            // The write that failed is the one that was next.
                            recordAttemptedGrantEdit(ref, hostsFailed ? null : grant, hostsFailed ? allowedHosts : null);
                        }
                        return all;
                    });
                }
                before = grantWrite.before();
                after = grantWrite.after();
                if (Boolean.TRUE.equals(body.sendAsData())) {
                    try {
                        SendAsDataWrite given = writeSendAsData(ref, true);
                        recorded &= given.recorded();
                        after = given.write().after();
                    } catch (ISecretProvider.SecretProviderException e) {
                        // The lists are stored: a 500 would read as "nothing was".
                        LOGGER.error("Stored the grant of " + sanitize(tenantId) + "/" + sanitize(keyName) + ", but not its sendAsData permission",
                                e);
                        sendAsDataFailed = true;
                    }
                }
            }

            Map<String, Object> response = grantResponse(ref, before, after, impact, dryRun);
            if (sendAsDataFailed) {
                response.merge("warning", "The grant was stored, but sendAsData could not be set. Send the request again.",
                        (first, second) -> first + " " + second);
            }
            if (wasSendableAsData && !VaultDataPlacement.isSendable(after)) {
                addCallsCutOff(response, ref, dryRun);
            }
            addAuditWarning(response, recorded);
            // A save confirms the lists it carries and no other. If the list this
            // request did not send still awaits confirmation, the secret is still not
            // handed out, and the answer says so instead of looking like a full repair.
            if (!dryRun && secretProvider.isGrantUnverified(ref)) {
                response.put("grantUnverified", true);
                response.put("grantUnverifiedNote", "This secret is still not handed out: "
                        + (allowedHosts == null ? "its allowedHosts were" : "part of its grant was")
                        + " changed outside EDDI and this request did not replace them. Review the list, then send it with "
                        + "PUT /secretstore/secrets/" + tenantId + "/" + keyName + "/grant, or confirm it as stored with "
                        + "POST /secretstore/secrets/" + tenantId + "/" + keyName + "/grant/accept.");
            }
            return Response.ok(response).build();
        } catch (ISecretProvider.SecretNotFoundException e) {
            var missing = new LinkedHashMap<String, Object>(Map.of("error", "Secret not found", "reference", ref.toReferenceString(), "action",
                    "Grants can only be changed on a secret that exists. Check the key name, or store the secret first."));
            addAuditWarning(missing, recorded);
            return Response.status(Response.Status.NOT_FOUND).entity(missing).build();
        } catch (ISecretProvider.HostsConflictException e) {
            // No allowedAgents here: a client reads that field as "the agent grant moved".
            var conflict = new LinkedHashMap<String, Object>();
            conflict.put("error", "The allowed hosts were changed since they were loaded");
            conflict.put("reference", ref.toReferenceString());
            conflict.put("conflict", "allowedHosts");
            conflict.put("allowedHosts", e.getCurrentAllowedHosts());
            conflict.put("action", withdrawn == null
                    ? "Nothing was written. Review the current host list and apply the edit again."
                    : "sendAsData was withdrawn, nothing else was written. Review the current host list and apply the edit again.");
            addAuditWarning(conflict, recorded);
            return Response.status(Response.Status.CONFLICT).entity(conflict).build();
        } catch (ISecretProvider.GrantConflictException e) {
            return grantConflictResponse(ref, e.getCurrentAllowedAgents(), hostsWrite != null, withdrawn != null, recorded);
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to update the grant of secret: " + sanitize(tenantId) + "/" + sanitize(keyName), e);
            var failed = new LinkedHashMap<String, Object>(Map.of("error", "Failed to update secret grant"));
            if (withdrawn != null) {
                failed.put("sendAsDataWithdrawn", true);
            }
            if (hostsWrite != null) {
                failed.put("hostsWritten", true);
            }
            addAuditWarning(failed, recorded);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(failed).build();
        }
    }

    /**
     * After this edit the secret is restricted to hosts and not allowed as data,
     * and before it was not: names the stored httpcalls that send it as data. Never
     * fails the answer, whose edit is stored.
     */
    private void addCallsCutOff(Map<String, Object> response, SecretReference ref, boolean dryRun) {
        if (apiCallPlacementGuard == null) {
            return;
        }
        try {
            var placing = apiCallPlacementGuard.callsPlacing(ref);
            response.put("configurationsSendingAsData", placing.calls());
            response.put("configurationsSendingAsDataComplete", placing.complete());
            if (!placing.calls().isEmpty()) {
                String warning = placing.calls().size()
                        + " place(s) in stored httpcalls and LLM configurations send this secret as data, outside a credential header or query parameter, which a secret "
                        + "restricted to hosts does not allow without sendAsData. Under eddi.vault.data-placement=enforce they "
                        + (dryRun ? "would be" : "are now") + " refused. Move the reference to a header, or send \"sendAsData\": true.";
                response.merge("warning", warning, (first, second) -> first + " " + second);
                if (!dryRun) {
                    LOGGER.warnf("[SECURITY] %s: %s %s", sanitize(ref.toReferenceString()), warning, sanitize(String.join("; ", placing.calls())));
                }
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("The httpcalls that send %s as data could not be listed: %s", sanitize(ref.toReferenceString()),
                    sanitize(e.getMessage()));
            response.put("configurationsSendingAsDataComplete", false);
        }
    }

    /** One committed write of the permission, and whether the ledger took it. */
    private record SendAsDataWrite(ISecretProvider.GrantWrite write, boolean recorded) {
    }

    /**
     * Writes the send-as-data permission, drops the cached copies and records the
     * change, in the order {@link #updateGrant} uses for the lists.
     */
    private SendAsDataWrite writeSendAsData(SecretReference ref, boolean allowed)
            throws ISecretProvider.SecretNotFoundException, ISecretProvider.SecretProviderException {
        ISecretProvider.GrantWrite write;
        try {
            write = secretProvider.updateSendAsData(ref, allowed);
        } catch (ISecretProvider.WriteOutcomeUnknownException e) {
            evictAfterFailure(ref, !allowed, e);
            if (grantService != null) {
                grantService.recordAttemptedSendAsDataEdit(ref, allowed, actor(), "rest");
            }
            throw e;
        }
        if (write.before().sendAsData() == allowed) {
            return new SendAsDataWrite(write, true);
        }
        return new SendAsDataWrite(write, evictThenRecord(() -> {
            if (allowed) {
                secretResolver.invalidateGrant(ref);
            } else {
                // Checked when a model is built, so the clients built with the permission must
                // go.
                secretResolver.invalidateCache(ref);
            }
        }, () -> recordGrantEdit(write)));
    }

    /**
     * The grant list from a {@link GrantRequest}, validated and de-duplicated.
     * <p>
     * An absent list is an error rather than the wildcard default
     * {@code storeSecret} applies: on an edit, "the field was missing from the
     * JSON" must not be a way to open a narrowed secret to every agent.
     * <p>
     * An <em>empty</em> list is refused for the same reason. Every other layer
     * reads {@code []} as unrestricted, so accepting it here would let a client
     * that filtered its list down to nothing open the secret to everyone with a
     * 200. The only way to say "all agents" on this endpoint is {@code ["*"]}, out
     * loud.
     *
     * @throws IllegalArgumentException
     *             with an operator-readable message
     */
    private static List<String> validatedGrant(GrantRequest body) {
        if (body == null || body.allowedAgents() == null) {
            throw new IllegalArgumentException(
                    "allowedAgents is required. Send the full replacement list, or [\"*\"] to allow every agent.");
        }
        return VaultGrantRequests.validatedGrant(body.allowedAgents());
    }

    /**
     * The optional precondition list only has to be comparable, not valid as a new
     * grant: it may legitimately hold an entry an older release stored that would
     * no longer pass {@link #validatedGrant}, a null one included: an editor sends
     * back what the listing showed. Bounded all the same, since it arrives in a
     * request body.
     */
    private static void validateExpectedGrant(List<String> expected) {
        if (expected == null) {
            return;
        }
        if (expected.size() > MAX_ALLOWED_AGENTS) {
            throw new IllegalArgumentException("expectedAllowedAgents must not contain more than " + MAX_ALLOWED_AGENTS + " entries.");
        }
    }

    /** Host lists as sets; an absent list and an empty one are equal. */
    private static boolean sameHosts(List<String> left, List<String> right) {
        return new HashSet<>(left == null ? List.<String>of() : left).equals(new HashSet<>(right == null ? List.<String>of() : right));
    }

    /**
     * 409 for a grant edit whose precondition no longer holds, with the grant as it
     * now stands so the editor can show it without another round trip.
     */
    private static Response grantConflictResponse(SecretReference ref, List<String> currentAllowedAgents) {
        return grantConflictResponse(ref, currentAllowedAgents, false, false, true);
    }

    /**
     * @param hostsWritten
     *            the host list of the same request is stored already
     * @param sendAsDataWithdrawn
     *            the same request has withdrawn the send-as-data permission already
     * @param recorded
     *            false when the ledger did not take the entry of that write
     */
    private static Response grantConflictResponse(SecretReference ref, List<String> currentAllowedAgents, boolean hostsWritten,
                                                  boolean sendAsDataWithdrawn, boolean recorded) {
        var body = new LinkedHashMap<String, Object>();
        body.put("error", "The grant was changed since it was loaded");
        body.put("reference", ref.toReferenceString());
        body.put("allowedAgents", SecretMetadata.canonicalGrant(currentAllowedAgents));
        body.put("hostsWritten", hostsWritten);
        body.put("action", hostsWritten
                ? "The allowedHosts of this request were written, its allowedAgents and description were not. Review the current grant "
                        + "and apply the edit again."
                : sendAsDataWithdrawn
                        ? "sendAsData was withdrawn, nothing else was written. Review the current grant and apply the edit again."
                        : "Nothing was written. Review the current grant and apply the edit again.");
        addAuditWarning(body, recorded);
        return Response.status(Response.Status.CONFLICT).entity(body).build();
    }

    /**
     * The metadata as it may leave over REST — with the {@code checksum} nulled
     * out. The stored checksum is a keyed value of the plaintext used for internal
     * dedup and value-match; exposing it hands an offline attacker a target to test
     * guesses against, so it never crosses the API boundary. A null field is
     * omitted from the response body, so callers simply see no {@code checksum}.
     */
    private static SecretMetadata withoutChecksum(SecretMetadata metadata) {
        if (metadata == null || metadata.checksum() == null) {
            return metadata;
        }
        return new SecretMetadata(metadata.tenantId(), metadata.keyName(), metadata.createdAt(), metadata.lastAccessedAt(),
                metadata.lastRotatedAt(), null, metadata.description(), metadata.allowedAgents(), metadata.allowedHosts(), metadata.sendAsData());
    }

    /**
     * One entry of {@code GET /{tenantId}}: the metadata without its checksum, plus
     * whether the secret may be sent anywhere and which configurations the last
     * startup scan found referencing it.
     */
    private SecretListing listing(SecretMetadata metadata, Set<String> unverified) {
        List<String> referencedBy = unrestrictedSecretsCheck == null
                ? null
                : unrestrictedSecretsCheck.referencedBy(new SecretReference(metadata.tenantId(), metadata.keyName())).orElse(null);
        return SecretListing.of(withoutChecksum(metadata), referencedBy, unverified.contains(metadata.keyName()));
    }

    /**
     * The response body for a grant update. Carries the previous list as well as
     * the new one — an operator changing a security control should be able to see
     * what it was, and a UI can diff the two without having re-read the secret
     * first.
     */
    private static Map<String, Object> grantResponse(SecretReference ref, SecretMetadata before, SecretMetadata after,
                                                     VaultGrantImpactAnalyzer.GrantImpact impact, boolean dryRun) {
        var losingAccess = impact.agentsLosingAccess();
        // LinkedHashMap, not Map.of: description is nullable and Map.of rejects nulls,
        // and a stable field order makes the response readable in a terminal.
        var response = new LinkedHashMap<String, Object>();
        response.put("reference", ref.toReferenceString());
        response.put("tenantId", ref.tenantId());
        response.put("keyName", ref.keyName());
        response.put("dryRun", dryRun);
        response.put("allowedAgents", after.allowedAgents());
        response.put("previousAllowedAgents", before.allowedAgents());
        response.put("grantsAllAgents", SecretMetadata.grantsAllAgents(after.allowedAgents()));
        response.put("allowedHosts", after.allowedHosts() == null ? List.of() : after.allowedHosts());
        response.put("sendAsData", after.sendAsData());
        response.put("description", after.description());
        // Echoed so the response itself evidences that a grant edit is not a rotation.
        response.put("createdAt", after.createdAt());
        response.put("lastRotatedAt", after.lastRotatedAt());
        response.put("agentsLosingAccess", losingAccess);
        // Said in the payload, not only in the docs: the list covers every recorded
        // deployment in the shared database plus this node's runtime registry. An
        // autoDeploy=false deployment made on another node is unrecorded, and one that
        // comes up on another node after the scan is not in it either. Advisory only:
        // the grant itself is enforced whenever a secret is resolved, for every agent,
        // whether this list names it or not.
        response.put("agentsLosingAccessScope", "cluster");
        // False when a source could not be read. True means every source was read, not
        // that every deployment in the cluster was seen (see above).
        response.put("agentsLosingAccessComplete", impact.complete());
        // One key, both reasons: an incomplete scan and a named casualty can be true
        // at once, and a second put() would have silently dropped whichever came
        // first.
        var warnings = new ArrayList<String>();
        if (!losingAccess.isEmpty()) {
            warnings.add(losingAccess.size() + " deployed agent(s) reference this secret and are not on the new grant list. "
                    + (dryRun
                            ? "If this change is applied, under eddi.vault.grant-enforcement=enforce they would be refused the secret — "
                                    + "the grant is checked whenever a secret is resolved — and their next deployment would be refused too. "
                            : "Under eddi.vault.grant-enforcement=enforce they are refused the secret on this node now, and on the others "
                                    + "as the change reaches them — the grant is checked "
                                    + "whenever a secret is resolved — and their next deployment is refused too. ")
                    + "Add them to allowedAgents, or remove the reference from their configuration first.");
        }
        if (!impact.complete()) {
            warnings.add("The deployed agents could not be listed in full, so this list may be short. Treat it as unknown "
                    + "rather than as empty before narrowing the grant.");
        }
        if (!warnings.isEmpty()) {
            response.put("warning", String.join(" ", warnings));
        }
        return response;
    }

    @Override
    public Response grantAgent(String tenantId, String keyName, String agentId, boolean dryRun) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        try {
            validateId(tenantId, "tenantId");
            validateId(keyName, "keyName");
            validateId(agentId, "agentId");
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }
        if (grantService == null) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(Map.of("error", "Grant service unavailable")).build();
        }

        var ref = new SecretReference(tenantId, keyName);
        try {
            var result = grantService.grantAgent(ref, agentId, actor(), "rest", dryRun);
            // An append removes nobody, so this is expected to be empty; computed
            // rather than assumed, so the response can never claim it falsely.
            var impact = grantImpactAnalyzer.agentsLosingAccess(ref, result.after().allowedAgents());
            var body = grantResponse(ref, result.before(), result.after(), impact, dryRun);
            body.put("changed", result.changed());
            body.put("agentId", agentId);
            addAuditWarning(body, result.recorded());
            return Response.ok(body).build();
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        } catch (ISecretProvider.SecretNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "Secret not found", "reference", ref.toReferenceString(), "action",
                            "Grants can only be changed on a secret that exists. Check the key name, or store the secret first."))
                    .build();
        } catch (ISecretProvider.GrantConflictException e) {
            return grantConflictResponse(ref, e.getCurrentAllowedAgents());
        } catch (ISecretProvider.GrantIntegrityException e) {
            // Adding to lists nobody has confirmed would confirm them on the way.
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", e.getMessage(), "conflict", "grantUnverified", "reference", ref.toReferenceString())).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to add an agent to the grant of secret: " + sanitize(tenantId) + "/" + sanitize(keyName), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Failed to update secret grant")).build();
        }
    }

    /**
     * Never throws: the edit is written already. False when the ledger did not take
     * it.
     */
    private boolean recordGrantEdit(ISecretProvider.GrantWrite write) {
        return grantService == null || grantService.recordGrantEdit(write, actor(), "rest");
    }

    /**
     * Drops the cached copies, then writes the ledger entry: a slow ledger must not
     * keep a revoked agent or host in use. The entry is written also when the
     * eviction fails, since the change is stored.
     */
    private static boolean evictThenRecord(Runnable eviction, BooleanSupplier entry) {
        boolean recorded;
        try {
            eviction.run();
        } finally {
            recorded = entry.getAsBoolean();
        }
        return recorded;
    }

    /**
     * What a grant edit leaves to evict, however it ended.
     *
     * @param hostsStored
     *            its host list is written
     * @param hostsFailed
     *            it sent a host list and that write is the one that failed
     * @param failure
     *            what ended it, or null
     */
    private void evictAfterGrantEdit(SecretReference ref, boolean hostsStored, boolean hostsFailed, Throwable failure) {
        if (failure == null) {
            if (hostsStored) {
                // The host list is checked when a model, embedding store or MCP client is
                // BUILT, and those are cached: their invalidation listeners drop them.
                secretResolver.invalidateCache(ref);
            } else {
                // The agent grant is checked at every resolution against a cached copy
                // (#1179), so the new one must reach every node now. The value and the host
                // list are unchanged: the clients built from the secret stay, and other
                // agents' MCP sessions are not closed.
                secretResolver.invalidateGrant(ref);
            }
            return;
        }
        boolean refused = failure instanceof ISecretProvider.HostsConflictException || failure instanceof ISecretProvider.GrantConflictException
                || failure instanceof ISecretProvider.SecretNotFoundException;
        if (refused && !hostsStored) {
            return; // Nothing was written.
        }
        // A write that failed may still have committed, its acknowledgement lost: a
        // narrowed grant left cached would keep admitting the removed agent until the
        // TTL. A spurious eviction costs one metadata read, and with the host list the
        // clients are built again.
        boolean hostsMayBeStored = hostsStored || hostsFailed && failure instanceof ISecretProvider.WriteOutcomeUnknownException;
        evictAfterFailure(ref, hostsMayBeStored, failure);
    }

    /**
     * Evicts what a failed call may have changed all the same. Never throws: the
     * caller must learn of {@code failure}.
     *
     * @param everything
     *            also the value and the clients built from it, not the grant alone
     */
    private void evictAfterFailure(SecretReference ref, boolean everything, Throwable failure) {
        try {
            if (everything) {
                secretResolver.invalidateCache(ref);
            } else {
                secretResolver.invalidateGrant(ref);
            }
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
            LOGGER.warnf("The cached copies of %s could not be dropped after a failed write; a server can use them until they expire: %s",
                    sanitize(ref.toReferenceString()), sanitize(e.getMessage()));
        }
    }

    /** After a write that may or may not be stored; a null list was not sent. */
    private void recordAttemptedGrantEdit(SecretReference ref, List<String> allowedAgents, List<String> allowedHosts) {
        if (grantService != null) {
            grantService.recordAttemptedGrantEdit(ref, allowedAgents, allowedHosts, actor(), "rest");
        }
    }

    /** The change is stored, so its missing entry is a warning, never an error. */
    private static void addAuditWarning(Map<String, Object> response, boolean recorded) {
        if (!recorded) {
            response.merge("warning", VaultGrantService.AUDIT_LOST_WARNING, (first, second) -> first + " " + second);
        }
    }

    /**
     * Who confirmed which grants; the confirmations themselves are written. False
     * when the ledger did not take an entry.
     */
    private boolean recordConfirmations(List<SecretMetadata> confirmed, String origin) {
        boolean recorded = true;
        if (grantService != null) {
            for (SecretMetadata secret : confirmed) {
                recorded &= grantService.recordConfirmation(secret, actor(), origin);
            }
        }
        return recorded;
    }

    private String actor() {
        return identity != null && !identity.isAnonymous() && identity.getPrincipal() != null ? identity.getPrincipal().getName() : null;
    }

    @Override
    public Response deleteSecret(String tenantId, String keyName) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        try {
            validateId(tenantId, "tenantId");
            validateId(keyName, "keyName");
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }
        try {
            var ref = new SecretReference(tenantId, keyName);
            secretProvider.delete(ref);
            secretResolver.invalidateCache(ref);
            return Response.noContent().build();
        } catch (ISecretProvider.SecretNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", "Secret not found")).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to delete secret: " + sanitize(tenantId) + "/" + sanitize(keyName), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Failed to delete secret")).build();
        }
    }

    @Override
    public Response getSecretMetadata(String tenantId, String keyName) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        try {
            validateId(tenantId, "tenantId");
            validateId(keyName, "keyName");
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }
        try {
            // As stored: an administrator has to be able to look at a grant that is not
            // believed in order to repair it. Nothing is decided from this answer.
            SecretMetadata metadata = secretProvider.getStoredMetadata(new SecretReference(tenantId, keyName));
            return Response.ok(withoutChecksum(metadata)).build();
        } catch (ISecretProvider.SecretNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", "Secret not found")).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to get secret metadata: " + sanitize(tenantId) + "/" + sanitize(keyName), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Failed to get metadata")).build();
        }
    }

    @Override
    public Response listSecrets(String tenantId) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        try {
            validateId(tenantId, "tenantId");
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }
        try {
            Set<String> unverified = secretProvider.unverifiedGrantKeys(tenantId);
            return Response.ok(secretProvider.listKeys(tenantId).stream().map(metadata -> listing(metadata, unverified)).toList()).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to list secrets for tenant: " + sanitize(tenantId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Failed to list secrets")).build();
        }
    }

    @Override
    public Response acceptStoredGrant(String tenantId, String keyName, GrantShown shown) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        try {
            validateId(tenantId, "tenantId");
            validateId(keyName, "keyName");
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }
        SecretReference reference = new SecretReference(tenantId, keyName);
        try {
            ISecretProvider.GrantConfirmation result = secretProvider.acceptStoredGrant(reference,
                    shown == null ? null : new ISecretProvider.ShownGrant(shown.allowedAgents(), shown.allowedHosts()));
            ISecretProvider.GrantAcceptance outcome = result.outcome();
            boolean recorded = true;
            if (outcome == ISecretProvider.GrantAcceptance.MALFORMED) {
                return Response.status(Response.Status.CONFLICT)
                        .entity(Map.of("conflict", "grantMalformed", "error",
                                "A list of this secret holds an entry that is not text, so its grant cannot be confirmed. Nothing was "
                                        + "confirmed. Edit its access to replace the lists: PUT /secretstore/secrets/" + tenantId + "/"
                                        + keyName + "/grant. If the secret is still marked grantUnverified after that, its record is damaged: "
                                        + "store it again with its value, description, allowedAgents and allowedHosts."))
                        .build();
            }
            if (outcome != ISecretProvider.GrantAcceptance.CHANGED) {
                // Before anything else can fail, and also when there was nothing left to
                // confirm: a repeat of a call whose answer was lost finds the grant
                // verified already, and what was cached before the confirmation must
                // still go. This secret only, here and on the other nodes: whatever
                // uses another secret is left alone.
                recorded = evictThenRecord(() -> secretResolver.invalidateCache(reference),
                        () -> outcome != ISecretProvider.GrantAcceptance.ACCEPTED
                                || recordConfirmations(List.of(result.confirmed()), "grant/accept"));
            }
            SecretMetadata now = withoutChecksum(secretProvider.getStoredMetadata(reference));
            if (outcome == ISecretProvider.GrantAcceptance.CHANGED) {
                // LinkedHashMap: the host list may be absent, and Map.of refuses nulls.
                var conflict = new LinkedHashMap<String, Object>();
                conflict.put("error", "The grant of this secret is not, or no longer, the one that was shown. Nothing was confirmed.");
                conflict.put("conflict", "grantChanged");
                conflict.put("allowedAgents", SecretMetadata.canonicalGrant(now.allowedAgents()));
                conflict.put("allowedHosts", now.allowedHosts() == null ? List.of() : now.allowedHosts());
                conflict.put("action", "Review the lists above, then confirm again with them, or change them with PUT /secretstore/secrets/"
                        + tenantId + "/" + keyName + "/grant.");
                return Response.status(Response.Status.CONFLICT).entity(conflict).build();
            }
            boolean accepted = outcome == ISecretProvider.GrantAcceptance.ACCEPTED;
            var response = new LinkedHashMap<String, Object>();
            response.put("accepted", accepted);
            response.put("secret", now);
            response.put("message", accepted
                    ? "The grant was confirmed as it was stored at that moment. 'secret' is what is stored now: if its agents or hosts "
                            + "are not the ones you confirmed, they were changed since."
                    : "Nothing to confirm: the grant of this secret is already verified.");
            addAuditWarning(response, recorded);
            return Response.ok(response).build();
        } catch (ISecretProvider.SecretNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", "Secret not found")).build();
        } catch (ISecretProvider.GrantIntegrityException e) {
            // Nothing can be confirmed right now; the message says how to get there.
            return Response.status(Response.Status.CONFLICT).entity(Map.of("error", e.getMessage(), "conflict", "tagKeyUnavailable")).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to confirm the stored grant of " + sanitize(tenantId) + "/" + sanitize(keyName), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Failed to confirm the stored grant")).build();
        }
    }

    @Override
    public Response acceptStoredGrants() {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        try {
            ISecretProvider.StoredGrantConfirmations result = secretProvider.acceptStoredGrants(null, null);
            List<SecretMetadata> accepted = result.confirmed().stream().map(RestSecretStore::withoutChecksum).toList();
            List<SecretMetadata> unresolved = result.unresolved().stream().map(RestSecretStore::withoutChecksum).toList();
            // Recorded also when the eviction fails: a repeat of the call would not name
            // these secrets again.
            boolean recorded = evictThenRecord(secretResolver::invalidateAll,
                    () -> recordConfirmations(result.confirmed(), "accept-stored-grants"));
            if (result.interrupted()) {
                // Each secret is confirmed by its own write, so these are confirmed
                // although the call failed. They are named here because a repeat finds
                // them verified and would not name them again.
                LOGGER.error("Confirming the stored grants stopped on a failure after " + accepted.size() + " secret(s)");
                var interrupted = new LinkedHashMap<String, Object>(
                        Map.of("error", "Failed to confirm all stored grants", "accepted", accepted, "unresolved", unresolved, "message",
                                "The call stopped on a failure after " + accepted.size() + " stored grant(s) were confirmed; they are listed "
                                        + "under 'accepted' with the lists that now count, and this is the only answer that lists them. "
                                        + "Repeat the call for the remaining secrets: GET /secretstore/secrets/{tenantId} marks them "
                                        + "with grantUnverified."));
                addAuditWarning(interrupted, recorded);
                return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(interrupted).build();
            }
            String message;
            if (!unresolved.isEmpty()) {
                // Said first: these are still refused, whatever else was confirmed.
                message = unresolved.size() + " secret(s) changed while they were being confirmed, or hold an entry that is not text, and "
                        + "are still not handed out: review each one under 'unresolved' and confirm it with "
                        + "POST /secretstore/secrets/{tenantId}/{keyName}/grant/accept, or replace its lists with PUT …/grant. "
                        + accepted.size() + " stored grant(s) were confirmed.";
            } else if (accepted.isEmpty()) {
                message = "Nothing to confirm: every stored grant is already verified.";
            } else {
                message = accepted.size() + " stored grant(s) were confirmed. Review the allowedAgents and allowedHosts of each secret "
                        + "listed; change one with PUT /secretstore/secrets/{tenantId}/{keyName}/grant.";
            }
            var response = new LinkedHashMap<String, Object>(Map.of("accepted", accepted, "unresolved", unresolved, "message", message));
            addAuditWarning(response, recorded);
            return Response.ok(response).build();
        } catch (ISecretProvider.GrantIntegrityException e) {
            return Response.status(Response.Status.CONFLICT).entity(Map.of("error", e.getMessage(), "conflict", "tagKeyUnavailable")).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to confirm the stored grants", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Failed to confirm the stored grants")).build();
        }
    }

    @Override
    public Response healthCheck() {
        boolean available = secretProvider.isAvailable();
        // The injected @ApplicationScoped provider is an ArC client proxy, whose class
        // is VaultSecretProvider_ClientProxy: name the bean behind it.
        var status = Map.of("status", available ? "UP" : "DOWN", "provider", ClientProxy.unwrap(secretProvider).getClass().getSimpleName(),
                "available", available);

        if (available) {
            return Response.ok(status).build();
        } else {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(status).build();
        }
    }

    @Override
    public Response rotateDek(String tenantId) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        try {
            validateId(tenantId, "tenantId");
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }
        try {
            int count = secretProvider.rotateDek(tenantId);
            secretResolver.invalidateAll(); // All cached secrets for this tenant may have changed
            return Response.ok(Map.of("tenantId", tenantId, "secretsReEncrypted", count, "message",
                    "DEK rotated successfully. " + count + " secrets re-encrypted.")).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to rotate DEK for tenant: " + sanitize(tenantId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "DEK rotation failed: " + e.getMessage())).build();
        }
    }

    @Override
    public Response rotateKek(KekRotationRequest body) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        if (body == null || body.oldMasterKey() == null || body.oldMasterKey().isBlank() || body.newMasterKey() == null
                || body.newMasterKey().isBlank()) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Both oldMasterKey and newMasterKey are required and must not be empty")).build();
        }
        if (body.newMasterKey().length() < 8) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", "New master key must be at least 8 characters")).build();
        }

        if (!(secretProvider instanceof VaultSecretProvider vaultProvider)) {
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "KEK rotation is only supported by VaultSecretProvider")).build();
        }

        try {
            int count = vaultProvider.rotateKek(body.oldMasterKey(), body.newMasterKey());
            secretResolver.invalidateAll(); // All cached secrets use the old KEK chain
            return Response.ok(Map.of("deksReEncrypted", count, "message", "KEK rotated successfully. " + count + " DEKs re-encrypted. "
                    + "IMPORTANT: Update the EDDI_VAULT_MASTER_KEY environment variable to the new key and restart.")).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to rotate KEK", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "KEK rotation failed: " + e.getMessage())).build();
        }
    }

    @Override
    public Response adoptMasterKey(boolean confirm) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        if (!confirm) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "confirm=true is required",
                            "action", "Only adopt the configured master key if the previous one is lost for good. During an unfinished KEK "
                                    + "rotation, re-run POST /secretstore/secrets/admin/rotate-kek instead — it recovers everything."))
                    .build();
        }
        if (!(secretProvider instanceof VaultSecretProvider vaultProvider)) {
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "Adopting a master key is only supported by VaultSecretProvider")).build();
        }
        try {
            var adoption = vaultProvider.adoptCurrentMasterKey();
            boolean recorded = evictThenRecord(secretResolver::invalidateAll,
                    () -> recordConfirmations(adoption.grants().confirmed(), "adopt-master-key"));
            var response = new LinkedHashMap<String, Object>(Map.of("tenantsNeedingReset", adoption.tenantsNeedingReset(), "systemValuesReset",
                    adoption.systemValuesReset(),
                    "checksumKeyReset", adoption.checksumKeyReset(), "grantsNeedConfirmation", adoption.grantsNeedConfirmation(),
                    // The same two lists accept-stored-grants answers with.
                    "accepted", adoption.grants().confirmed().stream().map(RestSecretStore::withoutChecksum).toList(),
                    "unresolved", adoption.grants().unresolved().stream().map(RestSecretStore::withoutChecksum).toList(),
                    "message", "The configured master key is now the vault's master key and new secrets can be stored. "
                            + (adoption.tenantsNeedingReset().isEmpty()
                                    ? "No tenant holds unreadable DEKs."
                                    : "Reset each tenant listed in tenantsNeedingReset with POST /secretstore/secrets/{tenantId}/reset?confirm=true — "
                                            + "their secrets were sealed under the lost key.")
                            + (adoption.checksumKeyReset() ? " " + RESTART_OTHERS_NOTE + " " + ERASURE_KEY_RESET_NOTE : "")
                            + (adoption.grantsNeedConfirmation()
                                    ? " Not every secret's allowed agents and hosts could be confirmed as stored, and those secrets can be "
                                            + "refused. Confirm them with POST /secretstore/secrets/admin/accept-stored-grants."
                                    : "")));
            addAuditWarning(response, recorded);
            return Response.ok(response).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to adopt the master key", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Adopting the master key failed")).build();
        }
    }

    @Override
    public Response resetTenant(String tenantId, boolean confirm) {
        var unavailable = vaultUnavailableResponse();
        if (unavailable.isPresent())
            return unavailable.get();

        if (!confirm) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "confirm=true is required",
                            "action", "Resetting a tenant permanently deletes every secret and DEK it holds. Only do this when its "
                                    + "secrets were sealed under a master key that is lost for good, then repeat the request with "
                                    + "?confirm=true."))
                    .build();
        }

        try {
            validateId(tenantId, "tenantId");
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }

        try {
            int deletedSecrets = secretProvider.resetTenant(tenantId);
            secretResolver.invalidateAll();
            return Response.ok(Map.of(
                    "tenantId", tenantId,
                    "secretsDeleted", deletedSecrets,
                    "message", "Vault reset for tenant '" + tenantId + "'. "
                            + deletedSecrets + " secret(s) deleted, DEK removed. "
                            + "The next secret store operation will generate a fresh DEK with the current master key."))
                    .build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to reset vault for tenant: " + sanitize(tenantId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "Vault reset failed: " + e.getMessage())).build();
        }
    }
}
