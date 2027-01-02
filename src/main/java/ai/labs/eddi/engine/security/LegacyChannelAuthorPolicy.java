/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.ChannelConnector;
import ai.labs.eddi.configs.agents.rest.RestAgentStore;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Decides who may write the deprecated {@code channels[]} connectors of an
 * agent: only an administrator may add, change or remove one.
 * <p>
 * Whoever holds the signing secret of a Slack connector can sign an event that
 * names any user of its workspace, and the turn then runs as that user, with
 * their shared memories. The channel API therefore refuses a Slack workspace, a
 * bot token or a signing secret that somebody else's integration already
 * serves; a connector on an agent had no such rule. Channel integrations are
 * the supported way for everybody else.
 * <p>
 * <b>Carry-over.</b> A connector list the version being replaced already had
 * passes, so an editor can still edit the rest of an agent an administrator
 * gave a connector. Unlike {@link LlmProviderAuthorPolicy}, a plaintext
 * credential does not stand for another one: replacing the signing secret is
 * the very change to refuse. An editor reads plaintext credentials as the
 * redaction marker; {@link #restoreHidden} puts the stored ones back when the
 * rest of the list is as it was read.
 * <p>
 * Inactive when {@code authorization.enabled=false}, like the other authoring
 * policies: then every caller is an administrator anyway.
 */
@ApplicationScoped
@SuppressWarnings("removal")
public class LegacyChannelAuthorPolicy {

    private static final String REFUSED = "Only eddi-admin may add, change or remove an agent's legacy channel connectors ('channels'). "
            + "Create a channel integration instead (POST /channelstore/channels, Channels in the Manager), or ask an administrator. The "
            + "other fields of the agent stay editable: send 'channels' back as you read it.";

    private final SecurityIdentity identity;
    private final boolean authorizationEnabled;

    @Inject
    public LegacyChannelAuthorPolicy(SecurityIdentity identity,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authorizationEnabled) {
        this.identity = identity;
        this.authorizationEnabled = authorizationEnabled;
    }

    /**
     * Refuses the write when the connectors of {@code candidate} are not exactly
     * those of {@code stored}, the version it replaces ({@code null} for a new
     * agent), and the caller is not an administrator.
     *
     * @throws ForbiddenException
     *             403 with a JSON {@code error}
     */
    public void requireMayAuthor(AgentConfiguration candidate, AgentConfiguration stored) {
        if (candidate == null || sameConnectors(candidate.getChannels(), stored == null ? null : stored.getChannels()) || mayAuthor()) {
            return;
        }
        throw new ForbiddenException(REFUSED, Response.status(Response.Status.FORBIDDEN).entity(Map.of("error", REFUSED))
                .type(MediaType.APPLICATION_JSON).build());
    }

    /**
     * Takes the connectors off an agent about to be created as a copy of another
     * one (a duplicate, an import), unless the caller is an administrator. A
     * channel is served by one agent, so the copy could not use them anyway.
     *
     * @return whether there were any to take off
     */
    public boolean dropFromCopy(AgentConfiguration copy) {
        if (copy.getChannels() == null || copy.getChannels().isEmpty() || mayAuthor()) {
            return false;
        }
        copy.setChannels(new ArrayList<>());
        return true;
    }

    /**
     * Whether the connectors carry the redaction marker in place of a credential.
     */
    public static boolean carriesMarker(AgentConfiguration candidate) {
        return candidate != null && candidate.getChannels() != null && !ConfigSecretRedactor.markerPaths(candidate.getChannels()).isEmpty();
    }

    /**
     * Replaces connectors that are exactly what a redacted read of {@code stored}
     * shows by the stored ones, so saving an agent as it was read does not fail on
     * the marker of a credential the caller never saw. Anything else is left alone
     * and refused for its marker.
     */
    public static void restoreHidden(AgentConfiguration candidate, AgentConfiguration stored) {
        if (stored == null || stored.getChannels() == null) {
            return;
        }
        var connectorsOnly = new AgentConfiguration();
        connectorsOnly.setChannels(stored.getChannels());
        AgentConfiguration asRead = ConfigSecretRedactor.redact(connectorsOnly, AgentConfiguration.class, RestAgentStore.NOT_CONFIGURATION);
        if (sameConnectors(candidate.getChannels(), asRead.getChannels())) {
            candidate.setChannels(stored.getChannels());
        }
    }

    /**
     * Whether two connector lists say the same, in the same order; a missing list
     * is an empty one.
     */
    public static boolean sameConnectors(List<ChannelConnector> a, List<ChannelConnector> b) {
        return contents(a).equals(contents(b));
    }

    private static List<Map<String, String>> contents(List<ChannelConnector> connectors) {
        List<Map<String, String>> contents = new ArrayList<>();
        for (ChannelConnector connector : connectors == null ? List.<ChannelConnector>of() : connectors) {
            Map<String, String> content = new HashMap<>();
            if (connector != null) {
                if (connector.getConfig() != null) {
                    connector.getConfig().forEach((key, value) -> content.put("config." + key, value));
                }
                content.put("type", String.valueOf(connector.getType()));
            }
            contents.add(content);
        }
        return contents;
    }

    /** The settings of the agent's Slack connectors that name a channel. */
    public static List<Map<String, String>> slackConnectors(AgentConfiguration agent) {
        List<Map<String, String>> connectors = new ArrayList<>();
        for (ChannelConnector connector : agent.getChannels() == null ? List.<ChannelConnector>of() : agent.getChannels()) {
            if (connector != null && connector.getType() != null && "slack".equalsIgnoreCase(connector.getType().toString())
                    && connector.getConfig() != null && connector.getConfig().get("channelId") != null) {
                connectors.add(connector.getConfig());
            }
        }
        return connectors;
    }

    /** Whether everybody may: without authorization nobody can be told apart. */
    public boolean isOpen() {
        return !authorizationEnabled;
    }

    /**
     * Whether the caller may write a connector, and put one into service.
     */
    public boolean mayAuthor() {
        if (!authorizationEnabled) {
            return true;
        }
        try {
            return identity != null && !identity.isAnonymous() && identity.hasRole("eddi-admin");
        } catch (RuntimeException outsideARequest) {
            // No request context, so no administrator to vouch for the connector.
            return false;
        }
    }
}
