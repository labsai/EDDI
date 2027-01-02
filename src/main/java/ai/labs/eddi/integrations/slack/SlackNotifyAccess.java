/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.hitl.model.HitlNotifyConfig;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Who may point pause cards at a Slack channel integration.
 * {@code hitlConfig.notify.slack.integration} names an integration, and a card
 * for the agent's or group's pauses is then posted with that integration's bot
 * token into its approval channel, in front of its approvers. Naming one is
 * therefore a use of it: the owner of the agent or group needs USE on the
 * integration, as a channel target needs USE on the agent it routes to.
 * <p>
 * <b>Pause time</b> ({@link #ownerMayUse}) is the control: the name is resolved
 * when the pause happens, so an integration created under that name, or renamed
 * to it, after the agent was saved is checked against the agent's owner then.
 * <b>Save time</b> ({@link #requireUseAtSave}) is early feedback for the
 * author; a name that matches no integration yet is accepted there.
 * <p>
 * With workspace enforcement off both admit everything, as every other USE
 * check does. The deployment default
 * ({@code eddi.slack.hitl.notify.default-integration}) is the operator's choice
 * and is not checked.
 */
@ApplicationScoped
public class SlackNotifyAccess {

    private static final Logger LOGGER = Logger.getLogger(SlackNotifyAccess.class);
    private static final String LABEL = "Slack channel integration";

    private final ChannelTargetRouter router;
    private final ResourceAccessGuard guard;
    private final WorkspaceSettings settings;
    private final IDocumentDescriptorStore descriptorStore;

    @Inject
    public SlackNotifyAccess(ChannelTargetRouter router, ResourceAccessGuard guard, WorkspaceSettings settings,
            IDocumentDescriptorStore descriptorStore) {
        this.router = router;
        this.guard = guard;
        this.settings = settings;
        this.descriptorStore = descriptorStore;
    }

    /** The integration an author named, or {@code null}. */
    public static String namedIntegration(HitlNotifyConfig notify) {
        if (notify == null || notify.getSlack() == null) {
            return null;
        }
        String named = notify.getSlack().getIntegration();
        return named == null || named.isBlank() ? null : named.trim();
    }

    /**
     * Refuses (403) a save whose {@code notify.slack.integration} names a Slack
     * integration the caller may not use — every integration carrying the name,
     * since a name shared by two resolves to neither but either could be renamed.
     */
    public void requireUseAtSave(HitlNotifyConfig notify) {
        String name = namedIntegration(notify);
        if (name == null || !settings.isEnforcing()) {
            return;
        }
        for (String id : router.resourceIdsByName(SlackPauseNotifier.CHANNEL_TYPE_SLACK, name)) {
            guard.requireUseAccess(id, LABEL);
        }
    }

    /**
     * Whether the owner of {@code ownerResourceId} (the paused agent or group) may
     * use {@code integration}, which was resolved from the name it configured.
     * Fails closed: an integration the router cannot name, or an owner that cannot
     * be read, is {@code false}. An unowned resource is checked as nobody, so only
     * a published integration is admitted.
     */
    public boolean ownerMayUse(String ownerResourceId, ChannelIntegrationConfiguration integration) {
        if (!settings.isEnforcing()) {
            return true;
        }
        Optional<String> integrationId = router.resourceIdOf(integration);
        if (integrationId.isEmpty() || ownerResourceId == null || ownerResourceId.isBlank()) {
            return false;
        }
        String owner;
        try {
            DocumentDescriptor descriptor = descriptorStore.readCurrentDescriptor(ownerResourceId);
            owner = descriptor == null ? null : descriptor.getOwnerId();
        } catch (Exception e) {
            LOGGER.warnf("Could not read the owner of %s for the Slack notify access check: %s", sanitize(ownerResourceId),
                    e.getMessage());
            return false;
        }
        return guard.principalMayUse(integrationId.get(), owner) || mayUseThroughATeam(integrationId.get(), owner);
    }

    /**
     * The teams of an agent's owner. Field-injected so the constructor keeps its
     * shape; null in hand-built tests, where no team share counts.
     */
    @Inject
    UserDirectory userDirectory;

    /**
     * Whether a share with a team counts, which the save accepts too: the teams the
     * owner's last sign-in listed.
     */
    private boolean mayUseThroughATeam(String integrationId, String owner) {
        if (userDirectory == null || owner == null) {
            return false;
        }
        try {
            List<String> teams = userDirectory.findForAccessCheck(owner).map(DirectoryUser::teams).orElse(List.of());
            return !teams.isEmpty() && guard.principalMayUse(integrationId, owner, teams, false);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the teams of an agent's owner for the Slack notify access check: %s", e.getMessage());
            return false;
        }
    }
}
