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
import ai.labs.eddi.secrets.SecretAccess;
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
    public Response listKeys(String agentId, String usageName) {
        Usage usage = Usage.parse(usageName);
        if (usage == null) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Unknown usage. Valid values: agent, knowledge-base, channel, signing")).build();
        }
        if (!secretProvider.isAvailable()) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(Map.of("error", "Secrets Vault is not configured")).build();
        }
        // An id the caller may not edit is treated as no id, not refused: a refusal
        // would confirm that the agent exists.
        String forAgent = agentId != null && !agentId.isBlank() && resourceAccessGuard.hasAccess(agentId, AccessLevel.EDIT) ? agentId : null;
        // With workspaces enforced, names can tell one team what another works on.
        boolean enforcing = resourceAccessGuard.settings().isEnforcing();
        boolean confined = enforcing && !resourceAccessGuard.isAdmin();
        try {
            List<SecretMetadata> stored = secretProvider.listKeys(SecretReference.DEFAULT_TENANT);
            List<SecretKeyView> keys = stored.stream()
                    .filter(metadata -> !isInternal(metadata))
                    .filter(metadata -> !confined || !SETUP_GENERATED.matcher(metadata.keyName()).matches())
                    // A key reserved for someone else's agent stays hidden whatever
                    // usage the caller names, and whether or not grants are enforced.
                    .filter(metadata -> !confined || Usage.AGENT.access(forAgent).permits(metadata.allowedAgents()))
                    .map(metadata -> view(metadata, usage, forAgent))
                    .filter(key -> !confined || key.state() == State.AVAILABLE)
                    .sorted(Comparator.comparing(SecretKeyView::keyName))
                    .toList();
            // Always true for a confined caller: whether something was left out is
            // itself something they should not learn.
            // The answer differs by caller: no cache may hand it to the next one.
            return Response.ok(new SecretKeyView.Listing(keys, confined || keys.size() < stored.size(), enforcing))
                    .header("Cache-Control", "private, no-store").build();
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.error("Failed to list the vault keys for agent authors", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(Map.of("error", "Failed to list vault keys")).build();
        }
    }

    private SecretKeyView view(SecretMetadata metadata, Usage usage, String forAgent) {
        State state = state(metadata, usage, forAgent);
        String description = metadata.description();
        boolean show = state == State.AVAILABLE && description != null && !description.startsWith(GENERATED_DESCRIPTION_PREFIX);
        return new SecretKeyView(metadata.keyName(), state, show ? description : null);
    }

    private State state(SecretMetadata metadata, Usage usage, String forAgent) {
        if (!granted(metadata, usage, forAgent)) {
            return State.AGENT_NOT_GRANTED;
        }
        return usage == Usage.SIGNING || SecretMetadata.restrictsHosts(metadata.allowedHosts()) ? State.AVAILABLE : State.NO_HOST_LIMIT;
    }

    /** The rule the resolver applies ({@link SecretAccess#permits}). */
    private boolean granted(SecretMetadata metadata, Usage usage, String forAgent) {
        // Under warn and off a grant stops no agent, so it is no reason to lock a key.
        return !grantsEnforced || usage.access(forAgent).permits(metadata.allowedAgents());
    }

    /** What a key is wanted for, which decides the checks it has to pass. */
    private enum Usage {
        AGENT, KNOWLEDGE_BASE, CHANNEL, SIGNING;

        private static final String PURPOSE = "key listing";

        /** @return the usage, or null for an unknown name */
        static Usage parse(String name) {
            if (name == null || name.isBlank()) {
                return AGENT;
            }
            return switch (name) {
                case "agent" -> AGENT;
                case "knowledge-base" -> KNOWLEDGE_BASE;
                case "channel" -> CHANNEL;
                case "signing" -> SIGNING;
                default -> null;
            };
        }

        SecretAccess access(String agentId) {
            return switch (this) {
                case AGENT -> agentId != null ? SecretAccess.agent(agentId) : SecretAccess.withoutAgent(PURPOSE);
                case KNOWLEDGE_BASE -> SecretAccess.withoutAgent(PURPOSE);
                case CHANNEL, SIGNING -> SecretAccess.outsideAgentGrants(PURPOSE);
            };
        }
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
