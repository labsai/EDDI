/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces.rest;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.variables.IGlobalVariableStore;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceRefusals;
import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.secrets.VaultGrantImpactAnalyzer;
import ai.labs.eddi.secrets.VaultGrantRequests;
import ai.labs.eddi.secrets.VaultGrantService;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * @see IRestSpaceResources
 */
@ApplicationScoped
@OrgBound
public class RestSpaceResources implements IRestSpaceResources {

    private static final Logger LOGGER = Logger.getLogger(RestSpaceResources.class);

    /** The vault's own key rule. */
    private static final Pattern KEY = Pattern.compile("[a-zA-Z0-9._-]{1,128}");

    /** The variable store's key rule. */
    private static final Pattern VARIABLE_KEY = Pattern.compile("[a-zA-Z0-9_.\\-]{1,128}");

    private final ResourceAccessGuard accessGuard;
    private final ISecretProvider secretProvider;
    private final SecretResolver secretResolver;
    private final IGlobalVariableStore variableStore;
    private final GlobalVariableResolver variableResolver;
    /** See {@link VaultGrantRequests#requireGrantOnCreate}. */
    private final VaultGrantGate.Mode grantEnforcement;

    /**
     * Checks a new secret's grant against the agents already deployed with a
     * reference to it (see {@link VaultGrantImpactAnalyzer#checkCreate}). Field
     * injected, as the REST layer's other optional collaborators are; null only in
     * tests that construct this class directly.
     */
    @Inject
    VaultGrantImpactAnalyzer grantImpactAnalyzer;

    /** Records who changed a secret's lists. */
    @Inject
    VaultGrantService grantService;

    @Inject
    public RestSpaceResources(ResourceAccessGuard accessGuard, ISecretProvider secretProvider, SecretResolver secretResolver,
            IGlobalVariableStore variableStore, GlobalVariableResolver variableResolver,
            @ConfigProperty(name = "eddi.vault.grant-enforcement", defaultValue = VaultGrantGate.DEFAULT_MODE_NAME) String grantEnforcement) {
        this(accessGuard, secretProvider, secretResolver, variableStore, variableResolver, VaultGrantGate.Mode.parseStrict(grantEnforcement));
    }

    RestSpaceResources(ResourceAccessGuard accessGuard, ISecretProvider secretProvider, SecretResolver secretResolver,
            IGlobalVariableStore variableStore, GlobalVariableResolver variableResolver, VaultGrantGate.Mode grantEnforcement) {
        this.accessGuard = accessGuard;
        this.secretProvider = secretProvider;
        this.secretResolver = secretResolver;
        this.variableStore = variableStore;
        this.variableResolver = variableResolver;
        this.grantEnforcement = grantEnforcement;
    }

    @Override
    public SpaceTenant readTenant(String space) {
        return new SpaceTenant(space, tenantOf(space));
    }

    // --- Secrets ---------------------------------------------------------------

    @Override
    public List<SpaceSecret> listSecrets(String space) {
        String tenant = tenantOf(space);
        requireVault();
        try {
            return secretProvider.listKeys(tenant).stream().map(RestSpaceResources::toSecret).toList();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.errorf(e, "Could not list the secrets of space tenant %s", sanitize(tenant));
            throw new InternalServerErrorException("The space's secrets could not be listed.");
        }
    }

    /** The header the other config endpoints carry their warnings in. */
    static final String WARNINGS_HEADER = "X-Eddi-Warnings";

    @Override
    public Response storeSecret(String space, String keyName, SecretWrite body) {
        String tenant = tenantOf(space);
        requireVault();
        requireKey(keyName, KEY);
        if (body == null || body.value() == null || body.value().isBlank()) {
            throw new BadRequestException("A secret value is required.");
        }
        var reference = new SecretReference(tenant, keyName);
        List<String> allowedAgents;
        List<String> allowedHosts;
        try {
            allowedAgents = VaultGrantRequests.validatedGrant(body.allowedAgents());
            allowedHosts = VaultHostAllowlist.requestedHosts(body.allowedHosts());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage());
        }
        try {
            String createWarning = null;
            SecretMetadata before = stored(reference);
            boolean defaultsGrant = false;
            if (before == null) {
                try {
                    VaultGrantRequests.requireGrantOnCreate(grantEnforcement, allowedAgents);
                    VaultGrantRequests.requireHostsOnCreate(grantEnforcement, body.allowedHosts());
                } catch (IllegalArgumentException e) {
                    throw new BadRequestException(e.getMessage());
                }
                if (allowedAgents == null) {
                    // warn / off: the convenience those modes opted into, said here.
                    defaultsGrant = true;
                    allowedAgents = List.of(SecretMetadata.WILDCARD_AGENT);
                }
                // As on RestSecretStore: refused (409) under enforce unless every node is
                // known to enforce grants at resolution, otherwise stored with a warning.
                // The caller is a member of this space, not necessarily of the spaces the
                // deployed agents belong to, so the text names only the agents they may view.
                if (grantImpactAnalyzer != null) {
                    var check = grantImpactAnalyzer.checkCreate(reference, allowedAgents, grantEnforcement,
                            agentId -> accessGuard.hasAccess(agentId, AccessLevel.VIEW));
                    if (check.refused()) {
                        throw new ClientErrorException(check.message(), Response.Status.CONFLICT);
                    }
                    createWarning = check.message();
                }
            }
            // The defaulted wildcard is not a list that was sent.
            List<String> sentAgents = defaultsGrant ? null : allowedAgents;
            boolean sendsLists = sentAgents != null || allowedHosts != null;
            ISecretProvider.GrantWrite write;
            try {
                // A default for a new secret only: see RestSecretStore.
                write = defaultsGrant
                        ? secretProvider.storeGrantingAllOnCreate(reference, body.value(), body.description(), allowedHosts)
                        : secretProvider.store(reference, body.value(), body.description(), allowedAgents, allowedHosts);
            } catch (ISecretProvider.WriteOutcomeUnknownException e) {
                // It may be stored: neither the old value nor the old lists may stay cached.
                try {
                    secretResolver.invalidateCache(reference);
                } catch (RuntimeException eviction) {
                    e.addSuppressed(eviction); // Logged with it; the caller must learn of the write.
                }
                if (sendsLists && e.isUpdate() && grantService != null) {
                    grantService.recordAttemptedGrantEdit(reference, sentAgents, allowedHosts, accessGuard.currentPrincipal(), "space");
                }
                throw e;
            }
            boolean recorded;
            try {
                // A model built with the old key, or with the unresolved reference, is cached
                // downstream — the same reason RestSecretStore always invalidates. Before the
                // ledger entry, so a slow ledger does not keep a revoked agent or host in use.
                secretResolver.invalidateCache(reference);
            } finally {
                recorded = !sendsLists || write.before() == null || grantService == null
                        || grantService.recordGrantEdit(write, accessGuard.currentPrincipal(), "space");
            }
            LOGGER.infof("Space secret stored: %s/%s by '%s'", sanitize(tenant), sanitize(keyName), sanitize(accessGuard.currentPrincipal()));
            // As stored: storing a value works also while the grant awaits confirmation.
            var ok = Response.ok(toSecret(secretProvider.getStoredMetadata(reference)));
            if (createWarning == null && secretProvider.isGrantUnverified(reference)) {
                createWarning = "The value was stored, but this secret is not used until an administrator confirms its allowed agents and "
                        + "hosts, or you store it again with both lists.";
            }
            if (!recorded) {
                createWarning = createWarning == null
                        ? VaultGrantService.AUDIT_LOST_WARNING
                        : createWarning + " " + VaultGrantService.AUDIT_LOST_WARNING;
            }
            if (createWarning != null) {
                // One header line: the message is built from ids and references, never a
                // value, and carries no line breaks.
                ok.header(WARNINGS_HEADER, createWarning.replaceAll("[\\r\\n]+", " "));
            }
            return ok.build();
        } catch (ISecretProvider.SecretNotFoundException e) {
            // Stored a moment ago and gone already: a concurrent delete won. Say what
            // happened rather than claiming success.
            throw new InternalServerErrorException("The secret was stored but could not be read back; it may have been deleted meanwhile.");
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.errorf(e, "Could not store space secret %s/%s", sanitize(tenant), sanitize(keyName));
            throw new InternalServerErrorException("The secret could not be stored.");
        }
    }

    @Override
    public Response deleteSecret(String space, String keyName) {
        String tenant = tenantOf(space);
        requireVault();
        requireKey(keyName, KEY);
        var reference = new SecretReference(tenant, keyName);
        try {
            secretProvider.delete(reference);
            secretResolver.invalidateCache(reference);
            LOGGER.infof("Space secret deleted: %s/%s by '%s'", sanitize(tenant), sanitize(keyName), sanitize(accessGuard.currentPrincipal()));
            return Response.noContent().build();
        } catch (ISecretProvider.SecretNotFoundException e) {
            throw new NotFoundException("No secret '" + sanitize(keyName) + "' in this space.");
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.errorf(e, "Could not delete space secret %s/%s", sanitize(tenant), sanitize(keyName));
            throw new InternalServerErrorException("The secret could not be deleted.");
        }
    }

    // --- Variables -------------------------------------------------------------

    @Override
    public List<SpaceVariable> listVariables(String space) {
        String tenant = tenantOf(space);
        return variableStore.listAll(tenant).stream()
                .map(variable -> new SpaceVariable(variable.key(), variable.value(), variable.description(),
                        variableReference(tenant, variable.key())))
                .toList();
    }

    @Override
    public Response storeVariable(String space, String key, VariableWrite body) {
        String tenant = tenantOf(space);
        requireKey(key, VARIABLE_KEY);
        if (body == null || body.value() == null) {
            throw new BadRequestException("A value is required.");
        }
        // The rule RestGlobalVariableStore applies to deployment-wide variables, for
        // the same reason: ${vars:...} resolves before ${vault:...}, and grants and
        // space membership are checked when an agent is DEPLOYED. A variable edited
        // afterwards to hold a vault or connection reference would point a running
        // agent at a secret nobody vetted. A space's secrets are referenced directly
        // instead — ${vault:<tenant>/<key>} — which the deploy check does see.
        if (referencesASecret(body.value()) && !accessGuard.isAdmin()) {
            throw new ForbiddenException("A space variable cannot hold a ${vault:...}, ${eddivault:...} or ${connection:...} reference "
                    + "unless an eddi-admin stores it. Reference the secret directly in the agent's configuration instead: "
                    + new SecretReference(tenant, "<key>").toReferenceString() + ".");
        }
        // Not exportable: a space's variables are the space's, and must not travel in
        // an agent export to a deployment where the same tenant id means nothing.
        variableStore.upsert(new GlobalVariable(tenant, key, body.value(), body.description(), false));
        variableResolver.invalidateCache();
        LOGGER.infof("Space variable set: %s/%s by '%s'", sanitize(tenant), sanitize(key), sanitize(accessGuard.currentPrincipal()));
        return Response.ok(new SpaceVariable(key, body.value(), body.description(), variableReference(tenant, key))).build();
    }

    @Override
    public Response deleteVariable(String space, String key) {
        String tenant = tenantOf(space);
        requireKey(key, VARIABLE_KEY);
        variableStore.delete(tenant, key);
        variableResolver.invalidateCache();
        LOGGER.infof("Space variable deleted: %s/%s by '%s'", sanitize(tenant), sanitize(key), sanitize(accessGuard.currentPrincipal()));
        return Response.noContent().build();
    }

    // --- Helpers ---------------------------------------------------------------

    /**
     * The tenant of a space the caller belongs to.
     * <p>
     * Membership, not administration: an administrator writes the deployment-wide
     * vault through {@code /secretstore}, and seeing every space does not make one
     * a member of a team whose secrets these are. Refusing here keeps "who can read
     * the finance team's variables" answerable by looking at the finance team.
     */
    private String tenantOf(String space) {
        if (space == null || space.isBlank()) {
            throw new BadRequestException("space is required — one of the spaces GET /workspaces lists.");
        }
        String trimmed = space.trim();
        if (!accessGuard.callerSpaces().spaces().contains(trimmed)) {
            // Still fail-closed and exact. The message no longer claims non-membership:
            // most often the id is the caller's own, sent without URL encoding.
            throw new ForbiddenException(SpaceRefusals.unknownSpaceParameter(trimmed));
        }
        return SpaceTenants.tenantFor(trimmed);
    }

    private void requireVault() {
        if (!secretProvider.isAvailable()) {
            throw new ServiceUnavailableException("The secrets vault is not configured on this deployment (EDDI_VAULT_MASTER_KEY is not set).");
        }
    }

    private static void requireKey(String key, Pattern rule) {
        if (key == null || !rule.matcher(key).matches()) {
            throw new BadRequestException("The name must be 1-128 letters, digits, dots, underscores or hyphens.");
        }
    }

    /** The secret as stored, or {@code null} when there is none. */
    private SecretMetadata stored(SecretReference reference) throws ISecretProvider.SecretProviderException {
        try {
            return secretProvider.getStoredMetadata(reference);
        } catch (ISecretProvider.SecretNotFoundException e) {
            return null;
        }
    }

    private static SpaceSecret toSecret(SecretMetadata metadata) {
        return new SpaceSecret(metadata.keyName(), new SecretReference(metadata.tenantId(), metadata.keyName()).toReferenceString(),
                metadata.description(), metadata.allowedAgents(), metadata.createdAt() == null ? null : metadata.createdAt().toString(),
                metadata.allowedHosts() == null ? List.of() : metadata.allowedHosts());
    }

    /**
     * A vault or connection reference — the same test RestGlobalVariableStore
     * applies.
     */
    private static boolean referencesASecret(String value) {
        return value != null && (SecretReference.isVaultReference(value) || ConnectionReference.contains(value));
    }

    private static String variableReference(String tenant, String key) {
        return "${vars:" + tenant + "/" + key + "}";
    }
}
