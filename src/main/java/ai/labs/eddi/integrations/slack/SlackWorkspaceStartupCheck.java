/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Names, at startup, the Slack integrations that declare no workspace
 * ({@code platformConfig.teamId}) — so an operator sees after an upgrade whose
 * users got a new id, before those users notice that the assistant no longer
 * remembers them.
 * <p>
 * Such an integration used to name its users {@code slack:<user>}. It now names
 * them {@code slack:<team>:<user>}, with the workspace Slack reports for its
 * bot token, and its events are refused while Slack does not confirm one.
 * Memories stored under the old id are not read by new conversations; an
 * administrator copies them (the warning names the call). Threads that were
 * open keep their conversation.
 * <p>
 * Advisory and never fatal: it runs off the startup thread, and any failure
 * ends in a DEBUG line. It reads the integrations and connectors known when it
 * runs: a legacy connector comes from a deployed agent, and agents are still
 * being deployed at startup, so the line says that such connectors may be
 * missing from it.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class SlackWorkspaceStartupCheck {

    private static final Logger LOGGER = Logger.getLogger(SlackWorkspaceStartupCheck.class);

    /** Integrations named in the warning; the rest are counted. */
    static final int MAX_NAMED = 50;

    private final ChannelTargetRouter channelTargetRouter;

    @Inject
    public SlackWorkspaceStartupCheck(ChannelTargetRouter channelTargetRouter) {
        this.channelTargetRouter = channelTargetRouter;
    }

    // CDI requires the @Observes parameter for event discovery; not read directly
    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:SlackWorkspaceStartupCheck.onStart", () -> Thread.ofVirtual().name("slack-workspace-check")
                .start(OrgPropagation.wrap(() -> {
                    try {
                        check();
                    } catch (RuntimeException e) {
                        LOGGER.debugf(e, "[SLACK] Could not check which Slack integrations declare no workspace: %s", e.getMessage());
                    }
                })));
    }

    /**
     * Logs the integrations concerned and returns their names; a legacy per-agent
     * connector, which has no name and never declares a workspace, is listed as
     * {@code (legacy connector)}.
     */
    List<String> check() {
        List<String> teamless = new ArrayList<>();
        for (ChannelTargetRouter.SigningIdentity identity : channelTargetRouter.getSigningIdentities("slack")) {
            if (identity.integrationName() == null) {
                teamless.add("(legacy connector)");
                continue;
            }
            ChannelIntegrationConfiguration integration = channelTargetRouter.getIntegrationByName("slack", identity.integrationName())
                    .orElse(null);
            String teamId = integration == null || integration.getPlatformConfig() == null
                    ? null
                    : integration.getPlatformConfig().get("teamId");
            if (integration != null && (teamId == null || teamId.isBlank())) {
                teamless.add(sanitize(identity.integrationName()));
            }
        }
        if (teamless.isEmpty()) {
            return teamless;
        }
        List<String> named = teamless.size() > MAX_NAMED ? teamless.subList(0, MAX_NAMED) : teamless;
        String more = teamless.size() > MAX_NAMED ? " and " + (teamless.size() - MAX_NAMED) + " more" : "";
        LOGGER.warnf("[SLACK] %d Slack integration(s) declare no workspace (platformConfig.teamId): %s%s. Their users are named "
                + "slack:<workspace>:<user> with the workspace Slack reports for the integration's bot token, and an event is refused "
                + "(403) while Slack does not confirm one, so each needs a valid platformConfig.botToken. Before this version such an "
                + "integration named its users slack:<user>: open threads keep their conversation, but new conversations do not read "
                + "memories stored under that id. An administrator copies a person's memories with POST "
                + "/usermemorystore/memories/slack/teamless-copy?slackUserId=<U…>&teamId=<T…> (docs/slack-integration.md"
                + "#slack-user-identity). Legacy connectors of agents that were still being deployed when this was read are not in "
                + "the list; they are held to the same rule.", teamless.size(), String.join(", ", named), more);
        return teamless;
    }
}
