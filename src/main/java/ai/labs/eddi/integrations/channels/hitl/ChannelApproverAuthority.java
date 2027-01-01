/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels.hitl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.hitl.model.HitlNotifyConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.slack.SlackNotifyAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Whether the approver list of a channel integration may decide for an agent or
 * a group.
 * <p>
 * Creating an integration takes USE on what it routes to, and its approver list
 * is a free setting. Without this rule everybody who may talk to an agent could
 * appoint themselves the approver of its tool calls. The list counts only when
 * somebody entitled to speak for the agent's oversight stands behind it:
 * <ul>
 * <li>the integration's <b>owner may edit</b> the agent or group — they could
 * change its approval settings anyway; or</li>
 * <li>the agent or group <b>names the integration itself</b>
 * ({@code hitlConfig.notify.slack}), its author's explicit choice, and its
 * owner may use the integration. The name is resolved when it is needed, so
 * naming one that does not exist (any more) leaves the choice to whoever
 * creates an integration of that name and shares it with the agent's owner;
 * or</li>
 * <li>it names none and the integration is the <b>deployment default</b>
 * ({@code eddi.slack.hitl.notify.default-integration}), the operator's
 * choice.</li>
 * </ul>
 * The owner's right is lent to everybody who may edit the integration, so
 * {@code RestChannelIntegrationStore} asks {@link #ownerMayEdit} too and
 * refuses a change of the list, or of the app behind it, by somebody who may
 * not edit the agents it would then decide for.
 * <p>
 * Every channel that can decide asks this twice: when it posts the card (no
 * buttons otherwise) and when a decision arrives, since shares change in
 * between. Only the REST and MCP routes stay open otherwise.
 * <p>
 * The owner is checked without a request: their own rights, their shares, and
 * those of the teams their last sign-in listed. That a person is an
 * administrator cannot be seen here, so an administrator's integration needs a
 * share on the agent too, or the agent has to name it. Anything unreadable is a
 * no. With workspaces not enforced every editor may edit every agent, and
 * everything is admitted.
 */
@ApplicationScoped
public class ChannelApproverAuthority {

    private static final Logger LOGGER = Logger.getLogger(ChannelApproverAuthority.class);
    private static final String CHANNEL_TYPE_SLACK = "slack";

    /** Shown on a card that has no buttons for this reason. */
    public static final String NOT_ENTITLED_NOTE = "This card has no buttons: the owner of this channel integration may not edit the agent or "
            + "group, so its approver list cannot decide here. Decide in the Manager or over the API (REST or MCP).";

    /** Shown to an approver whose decision is refused for this reason. */
    public static final String NOT_ENTITLED_REFUSAL = "Not applied: the owner of this channel integration may not (or no longer) edit the "
            + "agent or group, so its approver list cannot decide here. The request is still waiting. Decide it in the Manager or over the "
            + "API (REST or MCP).";

    private final ChannelTargetRouter router;
    private final ResourceAccessGuard guard;
    private final IAgentStore agentStore;
    private final IAgentGroupStore groupStore;
    private final UserDirectory userDirectory;
    private final String defaultSlackIntegration;

    @Inject
    public ChannelApproverAuthority(ChannelTargetRouter router, ResourceAccessGuard guard, IAgentStore agentStore, IAgentGroupStore groupStore,
            UserDirectory userDirectory,
            @ConfigProperty(name = "eddi.slack.hitl.notify.default-integration") Optional<String> defaultSlackIntegration) {
        this.router = router;
        this.guard = guard;
        this.agentStore = agentStore;
        this.groupStore = groupStore;
        this.userDirectory = userDirectory;
        this.defaultSlackIntegration = defaultSlackIntegration.map(String::trim).filter(name -> !name.isEmpty()).orElse(null);
    }

    /**
     * @param agentVersion
     *            the version the conversation is paused on: its configuration says
     *            which integration the agent names
     */
    public boolean mayDecideForAgent(ChannelIntegrationConfiguration integration, String agentId, Integer agentVersion) {
        return mayDecide(integration, agentId, () -> {
            AgentConfiguration agent = agentStore.read(agentId, agentVersion);
            return agent.getHitlConfig() == null ? null : agent.getHitlConfig().getNotify();
        });
    }

    /** As {@link #mayDecideForAgent}, for the approvals of a group discussion. */
    public boolean mayDecideForGroup(ChannelIntegrationConfiguration integration, String groupId) {
        return mayDecide(integration, groupId, () -> {
            AgentGroupConfiguration group = groupStore.read(groupId, groupStore.getCurrentResourceId(groupId).getVersion());
            return group.getHitlConfig() == null ? null : group.getHitlConfig().getNotify();
        });
    }

    @FunctionalInterface
    private interface NotifyReader {
        HitlNotifyConfig read() throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;
    }

    private boolean mayDecide(ChannelIntegrationConfiguration integration, String resourceId, NotifyReader notify) {
        if (!guard.settings().isEnforcing()) {
            return true;
        }
        if (integration == null || resourceId == null || resourceId.isBlank()) {
            return false;
        }
        try {
            String integrationId = idOf(integration);
            if (integrationId == null) {
                return false;
            }
            return ownerMayEdit(integrationId, resourceId) || named(integration, integrationId, resourceId, notify);
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException | RuntimeException e) {
            LOGGER.warnf("Could not tell whether channel integration '%s' may decide for %s - it may not: %s", sanitize(integration.getName()),
                    sanitize(resourceId), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Whether the owner of the integration {@code integrationId} may edit the agent
     * or group {@code resourceId}, as the decision rule judges it.
     */
    public boolean ownerMayEdit(String integrationId, String resourceId) {
        String owner = guard.ownerOf(integrationId);
        return guard.principalMayEdit(resourceId, owner, teamsOf(owner));
    }

    private boolean named(ChannelIntegrationConfiguration integration, String integrationId, String resourceId, NotifyReader notify)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        if (!CHANNEL_TYPE_SLACK.equalsIgnoreCase(integration.getChannelType()) || integration.getName() == null) {
            return false; // no other channel type can be named
        }
        String named = SlackNotifyAccess.namedIntegration(notify.read());
        return named == null
                ? integration.getName().equals(defaultSlackIntegration)
                : named.equals(integration.getName()) && guard.principalMayUse(integrationId, guard.ownerOf(resourceId));
    }

    /**
     * The integration's resource id. A turn can outlast the router's snapshot its
     * integration came from; the integration is then found by its name, which is
     * unique per channel type.
     */
    private String idOf(ChannelIntegrationConfiguration integration) {
        Optional<String> id = router.resourceIdOf(integration);
        if (id.isPresent()) {
            return id.get();
        }
        List<String> named = router.resourceIdsByName(integration.getChannelType(), integration.getName());
        return named.size() == 1 ? named.get(0) : null;
    }

    /**
     * The team subjects of the owner's last recorded sign-in; none when unknown.
     */
    private List<String> teamsOf(String owner) {
        return owner == null ? List.of() : userDirectory.findForAccessCheck(owner).map(DirectoryUser::teams).orElse(List.of());
    }
}
