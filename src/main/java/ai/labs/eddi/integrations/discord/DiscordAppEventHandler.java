/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.GdprDeletionResult;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Handles Discord's signed webhook events for an application ({@code POST
 * /integrations/discord/events/{applicationId}}):
 * <ul>
 * <li>{@code APPLICATION_AUTHORIZED} with a guild install
 * ({@code integration_type} 0): when the guild is in none of the application's
 * integrations' {@code allowedGuildIds}, a warning is logged and
 * {@code eddi_discord_app_events_total{outcome="guild_not_allowed"}} counts it
 * — someone added the bot to a server EDDI will not answer, which an operator
 * should know about (alert on the counter). Interactions from that server are
 * refused anyway.</li>
 * <li>{@code APPLICATION_AUTHORIZED} with a user install (1): warned and
 * counted as {@code user_install}; such interactions are refused.</li>
 * <li>{@code APPLICATION_DEAUTHORIZED}: Discord sends it "when the app is
 * deauthorized by a user", with the user only — there is no event for a bot
 * removed from a guild over HTTP (that is the Gateway's {@code GUILD_DELETE},
 * D3). With {@code eddi.discord.erase-on-deauthorize=true} the user's EDDI data
 * ({@code discord:<userId>}) is erased through the GDPR cascade. It is off by
 * default: that identity is shared by every Discord application on the
 * deployment, so one application's deauthorization would erase what the user
 * keeps with another.</li>
 * </ul>
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordAppEventHandler {

    private static final Logger LOGGER = Logger.getLogger(DiscordAppEventHandler.class);

    static final String AUTHORIZED = "APPLICATION_AUTHORIZED";
    static final String DEAUTHORIZED = "APPLICATION_DEAUTHORIZED";

    private final ChannelTargetRouter router;
    private final DiscordApiClient api;
    private final Instance<GdprComplianceService> gdpr;
    private final DiscordMetrics metrics;
    private final boolean eraseOnDeauthorize;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @Inject
    public DiscordAppEventHandler(ChannelTargetRouter router, DiscordApiClient api, Instance<GdprComplianceService> gdpr, DiscordMetrics metrics,
            @ConfigProperty(name = "eddi.discord.erase-on-deauthorize", defaultValue = "false") boolean eraseOnDeauthorize) {
        this.router = router;
        this.api = api;
        this.gdpr = gdpr;
        this.metrics = metrics != null ? metrics : DiscordMetrics.none();
        this.eraseOnDeauthorize = eraseOnDeauthorize;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Handles a verified event in the background.
     *
     * @param verifyingKey
     *            the public key that verified the request
     */
    public void dispatch(String applicationId, String verifyingKey, JsonNode event) {
        executor.submit(OrgPropagation.wrap(() -> {
            try {
                handle(applicationId, verifyingKey, event);
            } catch (Exception e) {
                LOGGER.errorf(e, "[DISCORD] Error handling a webhook event for application %s", sanitize(applicationId));
            }
        }));
    }

    void handle(String applicationId, String verifyingKey, JsonNode event) {
        String type = event.path("type").asText("");
        JsonNode data = event.path("data");
        List<ChannelIntegrationConfiguration> integrations = router.integrationsDeclaringApplication(DiscordChannelType.ID, applicationId);
        if (integrations.isEmpty() || !integrations.stream()
                .allMatch(cfg -> verifyingKey != null && verifyingKey.equals(DiscordChannelType.publicKey(cfg.getPlatformConfig())))) {
            // An event acts for the whole application, so it is taken only when every
            // integration of it carries the key that verified it. Otherwise one imported
            // with its own key (past the save-time proof) could sign events for it.
            // A deauthorization is not resent: the user id is what DELETE
            // /admin/gdpr/discord:<id>
            // needs to erase that user by hand.
            String userId = DEAUTHORIZED.equals(type) ? data.path("user").path("id").asText("") : "";
            LOGGER.warnf("[DISCORD] Webhook event %s for application %s ignored: its integrations do not all carry the key that "
                    + "verified it%s", sanitize(type), sanitize(applicationId), userId.isEmpty() ? "" : " (user " + sanitize(userId) + ")");
            metrics.appEvent("other", "key_disagreement");
            return;
        }
        switch (type) {
            case AUTHORIZED -> authorized(data, integrations, applicationId);
            case DEAUTHORIZED -> deauthorized(applicationId, verifyingKey, data, integrations);
            default -> metrics.appEvent("other", "ignored");
        }
    }

    private void authorized(JsonNode data, List<ChannelIntegrationConfiguration> integrations, String applicationId) {
        int integrationType = data.path("integration_type").asInt(-1);
        if (integrationType == 1) {
            LOGGER.warnf("[DISCORD] Application %s was added to a user account (user install). EDDI refuses user-installed "
                    + "commands; disable User Install in the Developer Portal.", sanitize(applicationId));
            metrics.appEvent("application_authorized", "user_install");
            return;
        }
        String guildId = data.path("guild").path("id").asText("");
        if (!allowedGuilds(integrations).contains(guildId)) {
            LOGGER.warnf("[DISCORD] Application %s was added to server %s, which none of its integrations allows. Its interactions "
                    + "there are refused; remove the bot from that server or add it to allowedGuildIds.", sanitize(applicationId),
                    sanitize(guildId));
            metrics.appEvent("application_authorized", "guild_not_allowed");
            return;
        }
        LOGGER.infof("[DISCORD] Application %s was added to allowed server %s", sanitize(applicationId), sanitize(guildId));
        metrics.appEvent("application_authorized", "allowed");
    }

    private void deauthorized(String applicationId, String verifyingKey, JsonNode data, List<ChannelIntegrationConfiguration> integrations) {
        String userId = data.path("user").path("id").asText("");
        if (!DiscordChannelType.isSnowflake(userId)) {
            metrics.appEvent("application_deauthorized", "ignored");
            return;
        }
        if (!eraseOnDeauthorize) {
            LOGGER.infof("[DISCORD] A user deauthorized application %s; erasure on deauthorization is off "
                    + "(eddi.discord.erase-on-deauthorize)", sanitize(applicationId));
            metrics.appEvent("application_deauthorized", "erasure_disabled");
            return;
        }
        if (gdpr == null || !gdpr.isResolvable()) {
            LOGGER.warnf("[DISCORD] Erasure after a deauthorization of application %s was skipped: the GDPR service is unavailable "
                    + "(user %s)", sanitize(applicationId), sanitize(userId));
            metrics.appEvent("application_deauthorized", "erasure_failed");
            return;
        }
        if (!keyIsDiscords(applicationId, verifyingKey, integrations)) {
            // The user id is what DELETE /admin/gdpr/discord:<id> needs: Discord does not
            // resend.
            LOGGER.warnf("[DISCORD] Erasure after a deauthorization of application %s refused: Discord did not confirm the key "
                    + "that signed the event (user %s)", sanitize(applicationId), sanitize(userId));
            metrics.appEvent("application_deauthorized", "erasure_unproven");
            return;
        }
        try {
            GdprDeletionResult result = gdpr.get().deleteUserData(DiscordUserIdentity.eddiUserId(userId));
            if (result == null || !result.complete()) {
                // The cascade records a failed step and carries on; data may remain.
                LOGGER.errorf("[DISCORD] Erasure after a deauthorization of application %s is incomplete (user %s); failed steps: %s, "
                        + "outstanding: %s",
                        sanitize(applicationId), sanitize(userId), result == null ? "unknown" : result.failedSteps(),
                        result == null ? "unknown" : result.outstanding());
                metrics.appEvent("application_deauthorized", "erasure_failed");
                return;
            }
            LOGGER.infof("[DISCORD] Erased the data of a user who deauthorized application %s", sanitize(applicationId));
            metrics.appEvent("application_deauthorized", "erased");
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "[DISCORD] Erasure after a deauthorization of application %s failed (user %s)", sanitize(applicationId),
                    sanitize(userId));
            metrics.appEvent("application_deauthorized", "erasure_failed");
        }
    }

    /** The union of the application's integrations' allowed guilds. */
    private static Set<String> allowedGuilds(List<ChannelIntegrationConfiguration> integrations) {
        Set<String> guilds = new HashSet<>();
        for (ChannelIntegrationConfiguration integration : integrations) {
            guilds.addAll(DiscordChannelType.allowedGuilds(integration.getPlatformConfig()));
        }
        return guilds;
    }

    /**
     * Whether Discord itself confirms, asked with an integration's bot token, that
     * {@code verifyingKey} is the application's key. Run before the one
     * irreversible thing an event can cause, so a key that only ever passed through
     * an import cannot erase anyone. Every integration's credential is tried until
     * one confirms both: a credential that answers for another application (a vault
     * secret since replaced with another bot's token) proves nothing either way,
     * and the same application asked with another credential reports the same key.
     */
    private boolean keyIsDiscords(String applicationId, String verifyingKey, List<ChannelIntegrationConfiguration> integrations) {
        if (api == null) {
            return false;
        }
        for (ChannelIntegrationConfiguration integration : integrations) {
            try {
                DiscordResponse response = api.currentApplication(integration);
                if (response.ok() && applicationId.equals(response.body().path("id").asText(""))
                        && verifyingKey.equalsIgnoreCase(response.body().path("verify_key").asText(""))) {
                    return true;
                }
            } catch (DiscordDeliveryException e) {
                LOGGER.debugf("[DISCORD] Could not confirm application %s's key: %s", sanitize(applicationId), e.getMessage());
            }
        }
        return false;
    }
}
