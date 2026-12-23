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
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.rest.SecretKeyView.State;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Implementation of {@link IRestSecretKeys}. */
@ApplicationScoped
@OrgBound
public class RestSecretKeys implements IRestSecretKeys {

    private static final Logger LOGGER = Logger.getLogger(RestSecretKeys.class);

    private final ISecretProvider secretProvider;
    private final ResourceAccessGuard resourceAccessGuard;

    @Inject
    public RestSecretKeys(ISecretProvider secretProvider, ResourceAccessGuard resourceAccessGuard) {
        this.secretProvider = secretProvider;
        this.resourceAccessGuard = resourceAccessGuard;
    }

    @Override
    public Response listKeys(String agentId) {
        if (!secretProvider.isAvailable()) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(Map.of("error", "Secrets Vault is not configured")).build();
        }
        // An id the caller may not edit is treated as no id, not refused: a refusal
        // would confirm that the agent exists.
        String forAgent = agentId != null && !agentId.isBlank() && resourceAccessGuard.hasAccess(agentId, AccessLevel.EDIT) ? agentId : null;
        // With workspaces enforced, names of keys granted elsewhere can tell one
        // team what another works on.
        boolean lockedHidden = resourceAccessGuard.settings().isEnforcing() && !resourceAccessGuard.isAdmin();
        try {
            List<SecretKeyView> keys = secretProvider.listKeys(SecretReference.DEFAULT_TENANT).stream()
                    .filter(metadata -> !isConversationSecret(metadata))
                    .map(metadata -> view(metadata, forAgent))
                    .filter(key -> !lockedHidden || key.state() == State.AVAILABLE)
                    .sorted(Comparator.comparing(SecretKeyView::keyName))
                    .toList();
            return Response.ok(new SecretKeyView.Listing(keys, lockedHidden)).build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to list the vault keys for agent authors", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Failed to list vault keys")).build();
        }
    }

    private static SecretKeyView view(SecretMetadata metadata, String forAgent) {
        State state = state(metadata, forAgent);
        return new SecretKeyView(metadata.keyName(), state, state == State.AVAILABLE ? metadata.description() : null);
    }

    private static State state(SecretMetadata metadata, String forAgent) {
        List<String> allowedAgents = metadata.allowedAgents();
        if (!SecretMetadata.grantsAllAgents(allowedAgents) && (forAgent == null || !allowedAgents.contains(forAgent))) {
            return State.AGENT_NOT_GRANTED;
        }
        return SecretMetadata.restrictsHosts(metadata.allowedHosts()) ? State.AVAILABLE : State.NO_HOST_LIMIT;
    }

    /**
     * Whether an end user typed this secret into a conversation. Such a slot
     * belongs to that user, and its name carries a hash of their id. The older slot
     * format, {@code <agentId>.<name>}, has no reserved shape and is recognised by
     * its grant to exactly that agent.
     */
    private static boolean isConversationSecret(SecretMetadata metadata) {
        if (AutoVaultedSecrets.isReservedName(metadata.keyName())) {
            return true;
        }
        List<String> allowedAgents = metadata.allowedAgents();
        return !SecretMetadata.grantsAllAgents(allowedAgents) && allowedAgents.size() == 1
                && metadata.keyName().startsWith(allowedAgents.getFirst() + ".");
    }
}
