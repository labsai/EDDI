/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.rest;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.rest.SecretKeyView.State;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Implementation of {@link IRestSecretKeys}. */
@ApplicationScoped
@OrgBound
public class RestSecretKeys implements IRestSecretKeys {

    private static final Logger LOGGER = Logger.getLogger(RestSecretKeys.class);

    /** {@code <agentId>.<name>}: a MongoDB or a PostgreSQL agent id, then a dot. */
    private static final Pattern AGENT_ID_PREFIX = Pattern.compile("^(?:[0-9a-f]{24}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})\\..+");
    /**
     * The name agent setup makes up for a pasted key; it contains the agent's name.
     */
    private static final Pattern SETUP_GENERATED = Pattern.compile("^setup\\..+\\.\\d{10,}(?:-[0-9a-f]+)?\\.(?:apiKey|apiAuth)$");
    /**
     * Descriptions EDDI writes itself; the one from agent setup names the agent.
     */
    private static final String GENERATED_DESCRIPTION_PREFIX = "Auto-vaulted ";

    private final ISecretProvider secretProvider;
    private final ResourceAccessGuard resourceAccessGuard;
    private final boolean grantsEnforced;

    @Inject
    public RestSecretKeys(ISecretProvider secretProvider, ResourceAccessGuard resourceAccessGuard,
            @ConfigProperty(name = "eddi.vault.grant-enforcement", defaultValue = VaultGrantGate.DEFAULT_MODE_NAME) String grantEnforcement) {
        this.secretProvider = secretProvider;
        this.resourceAccessGuard = resourceAccessGuard;
        this.grantsEnforced = VaultGrantGate.Mode.parseStrict(grantEnforcement) == VaultGrantGate.Mode.ENFORCE;
    }

    @Override
    public Response listKeys(String agentId) {
        if (!secretProvider.isAvailable()) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(Map.of("error", "Secrets Vault is not configured")).build();
        }
        // An id the caller may not edit is treated as no id, not refused: a refusal
        // would confirm that the agent exists.
        String forAgent = agentId != null && !agentId.isBlank() && resourceAccessGuard.hasAccess(agentId, AccessLevel.EDIT) ? agentId : null;
        // With workspaces enforced, names can tell one team what another works on.
        boolean confined = resourceAccessGuard.settings().isEnforcing() && !resourceAccessGuard.isAdmin();
        try {
            List<SecretMetadata> stored = secretProvider.listKeys(SecretReference.DEFAULT_TENANT);
            List<SecretKeyView> keys = stored.stream()
                    .filter(metadata -> !isInternal(metadata))
                    .filter(metadata -> !confined || !SETUP_GENERATED.matcher(metadata.keyName()).matches())
                    .map(metadata -> view(metadata, forAgent))
                    .filter(key -> !confined || key.state() == State.AVAILABLE)
                    .sorted(Comparator.comparing(SecretKeyView::keyName))
                    .toList();
            // Always true for a confined caller: whether something was left out is
            // itself something they should not learn.
            return Response.ok(new SecretKeyView.Listing(keys, confined || keys.size() < stored.size())).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to list the vault keys for agent authors", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Failed to list vault keys")).build();
        }
    }

    private SecretKeyView view(SecretMetadata metadata, String forAgent) {
        State state = state(metadata, forAgent);
        String description = metadata.description();
        boolean show = state == State.AVAILABLE && description != null && !description.startsWith(GENERATED_DESCRIPTION_PREFIX);
        return new SecretKeyView(metadata.keyName(), state, show ? description : null);
    }

    private State state(SecretMetadata metadata, String forAgent) {
        List<String> allowedAgents = metadata.allowedAgents();
        // Under warn and off a grant refuses nobody, so it is no reason to lock a key.
        if (grantsEnforced && !SecretMetadata.grantsAllAgents(allowedAgents) && (forAgent == null || !allowedAgents.contains(forAgent))) {
            return State.AGENT_NOT_GRANTED;
        }
        return SecretMetadata.restrictsHosts(metadata.allowedHosts()) ? State.AVAILABLE : State.NO_HOST_LIMIT;
    }

    /**
     * Whether nobody picks this secret by hand: an agent's private signing key,
     * which no reference may resolve, or one that a user typed into a conversation.
     * The latter belongs to that user, and its name carries a hash of their id. The
     * older conversation format, {@code <agentId>.<name>}, is recognised by the id
     * and not by its grant, which an administrator may have changed.
     */
    private static boolean isInternal(SecretMetadata metadata) {
        String keyName = metadata.keyName();
        return SecretReference.isReservedKeyName(keyName) || AutoVaultedSecrets.isReservedName(keyName)
                || AGENT_ID_PREFIX.matcher(keyName).matches();
    }
}
