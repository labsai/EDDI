/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.GdprDeletionResult;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DiscordAppEventHandler")
class DiscordAppEventHandlerTest {

    private static final String APP = DiscordChannelTypeTest.APP;
    private static final String USER = "555555555555555555";

    private final ObjectMapper mapper = new ObjectMapper();
    private ChannelTargetRouter router;
    private GdprComplianceService gdpr;
    private Instance<GdprComplianceService> gdprInstance;
    private SimpleMeterRegistry meters;
    private DiscordApiClient api;
    private static final String KEY = "ab".repeat(32);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        router = mock(ChannelTargetRouter.class);
        var integration = new ChannelIntegrationConfiguration();
        integration.setName("a");
        integration.setPlatformConfig(DiscordChannelTypeTest.valid());
        when(router.integrationsDeclaringApplication("discord", APP)).thenReturn(List.of(integration));
        gdpr = mock(GdprComplianceService.class);
        gdprInstance = mock(Instance.class);
        when(gdprInstance.isResolvable()).thenReturn(true);
        when(gdprInstance.get()).thenReturn(gdpr);
        meters = new SimpleMeterRegistry();
        api = mock(DiscordApiClient.class);
        when(api.currentApplication(any())).thenReturn(application(APP, KEY));
    }

    private DiscordResponse application(String id, String key) {
        return new DiscordResponse(200, mapper.createObjectNode().put("id", id).put("verify_key", key), 0);
    }

    private DiscordAppEventHandler handler(boolean erase) {
        return new DiscordAppEventHandler(router, api, gdprInstance, new DiscordMetrics(meters), erase);
    }

    private void handle(boolean erase, String json) throws Exception {
        handler(erase).handle(APP, KEY, event(json));
    }

    private JsonNode event(String json) throws Exception {
        return mapper.readTree(json);
    }

    private double count(String event, String outcome) {
        var counter = meters.find("eddi_discord_app_events_total").tags("event", event, "outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("the async hand-off carries the submitter's org binding onto the worker thread")
    void handleAsyncCarriesTheOrg() throws Exception {
        OrgId acme = OrgId.DEFAULT;
        var seen = new AtomicReference<Optional<OrgId>>();
        var done = new CountDownLatch(1);
        when(router.integrationsDeclaringApplication("discord", APP)).thenAnswer(inv -> {
            seen.set(OrgContext.current());
            done.countDown();
            return List.of();
        });
        var handler = handler(false);
        OrgContext.runAs(acme, () -> handler.handleAsync(APP, KEY, mapper.createObjectNode().put("type", "APPLICATION_AUTHORIZED")));
        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertEquals(Optional.of(acme), seen.get());
    }

    @Test
    @DisplayName("the bot added to a server outside allowedGuildIds is flagged")
    void guildOutsideTheAllowList() throws Exception {
        handler(false).handle(APP, KEY, event("{\"type\":\"APPLICATION_AUTHORIZED\",\"data\":{\"integration_type\":0,"
                + "\"guild\":{\"id\":\"223456789012345678\"}}}"));
        assertEquals(1, count("application_authorized", "guild_not_allowed"));
    }

    @Test
    void anAllowedGuildIsCountedAsAllowed() throws Exception {
        handler(false).handle(APP, KEY, event("{\"type\":\"APPLICATION_AUTHORIZED\",\"data\":{\"integration_type\":0,"
                + "\"guild\":{\"id\":\"" + DiscordChannelTypeTest.GUILD + "\"}}}"));
        assertEquals(1, count("application_authorized", "allowed"));
    }

    @Test
    void aUserInstallIsFlagged() throws Exception {
        handler(false).handle(APP, KEY, event("{\"type\":\"APPLICATION_AUTHORIZED\",\"data\":{\"integration_type\":1,\"user\":{\"id\":\""
                + USER + "\"}}}"));
        assertEquals(1, count("application_authorized", "user_install"));
    }

    @Test
    @DisplayName("deauthorization erases nothing by default")
    void deauthorizationErasesNothingByDefault() throws Exception {
        handler(false).handle(APP, KEY, event("{\"type\":\"APPLICATION_DEAUTHORIZED\",\"data\":{\"user\":{\"id\":\"" + USER + "\"}}}"));
        verify(gdpr, never()).deleteUserData(anyString());
        assertEquals(1, count("application_deauthorized", "erasure_disabled"));
    }

    @Test
    @DisplayName("with erase-on-deauthorize, the user's discord: identity is erased")
    void deauthorizationErasesWhenEnabled() throws Exception {
        when(gdpr.deleteUserData(anyString())).thenReturn(result(List.of()));
        handler(true).handle(APP, KEY, event("{\"type\":\"APPLICATION_DEAUTHORIZED\",\"data\":{\"user\":{\"id\":\"" + USER + "\"}}}"));
        verify(gdpr).deleteUserData("discord:" + USER);
        assertEquals(1, count("application_deauthorized", "erased"));
    }

    @Test
    void aMalformedUserIsIgnored() throws Exception {
        handler(true).handle(APP, KEY, event("{\"type\":\"APPLICATION_DEAUTHORIZED\",\"data\":{\"user\":{\"id\":\"x:y\"}}}"));
        verify(gdpr, never()).deleteUserData(anyString());
        assertEquals(1, count("application_deauthorized", "ignored"));
    }

    @Test
    @DisplayName("an erasure whose cascade left a step undone is counted as failed, not erased")
    void anIncompleteErasureIsCountedAsFailed() throws Exception {
        when(gdpr.deleteUserData(anyString())).thenReturn(result(List.of("userMemories")));
        handler(true).handle(APP, KEY, event("{\"type\":\"APPLICATION_DEAUTHORIZED\",\"data\":{\"user\":{\"id\":\"" + USER + "\"}}}"));
        assertEquals(1, count("application_deauthorized", "erasure_failed"));
        assertEquals(0, count("application_deauthorized", "erased"));
    }

    private static GdprDeletionResult result(List<String> failedSteps) {
        return new GdprDeletionResult("discord:" + USER, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, failedSteps, Instant.now());
    }

    @Test
    void aFailedErasureIsCounted() throws Exception {
        when(gdpr.deleteUserData(anyString())).thenThrow(new IllegalStateException("db"));
        handler(true).handle(APP, KEY, event("{\"type\":\"APPLICATION_DEAUTHORIZED\",\"data\":{\"user\":{\"id\":\"" + USER + "\"}}}"));
        assertEquals(1, count("application_deauthorized", "erasure_failed"));
    }

    @Test
    @DisplayName("an event signed with a key not every integration carries is ignored")
    void eventFromADisagreeingKeyIsIgnored() throws Exception {
        handler(true).handle(APP, "cd".repeat(32), event("{\"type\":\"APPLICATION_DEAUTHORIZED\",\"data\":{\"user\":{\"id\":\""
                + USER + "\"}}}"));
        verify(gdpr, never()).deleteUserData(anyString());
        assertEquals(1, count("other", "key_disagreement"));
    }

    @Test
    @DisplayName("erasure needs Discord to confirm, with the bot token, that the signing key is the application's")
    void erasureNeedsDiscordsConfirmation() throws Exception {
        when(api.currentApplication(any())).thenReturn(application(APP, "cd".repeat(32)));
        handle(true, "{\"type\":\"APPLICATION_DEAUTHORIZED\",\"data\":{\"user\":{\"id\":\"" + USER + "\"}}}");
        verify(gdpr, never()).deleteUserData(anyString());
        assertEquals(1, count("application_deauthorized", "erasure_unproven"));
        when(api.currentApplication(any())).thenThrow(new DiscordDeliveryException("down"));
        handle(true, "{\"type\":\"APPLICATION_DEAUTHORIZED\",\"data\":{\"user\":{\"id\":\"" + USER + "\"}}}");
        verify(gdpr, never()).deleteUserData(anyString());
    }

    @Test
    @DisplayName("a credential that answers for another application does not end the check: the next integration's confirms")
    void aMismatchedCredentialIsNotTheLastWord() throws Exception {
        var first = new ChannelIntegrationConfiguration();
        first.setName("a");
        first.setPlatformConfig(DiscordChannelTypeTest.valid());
        var second = new ChannelIntegrationConfiguration();
        second.setName("b");
        second.setPlatformConfig(DiscordChannelTypeTest.valid());
        when(router.integrationsDeclaringApplication("discord", APP)).thenReturn(List.of(first, second));
        when(api.currentApplication(first)).thenReturn(application("999999999999999999", "ef".repeat(32)));
        when(api.currentApplication(second)).thenReturn(application(APP, KEY));
        when(gdpr.deleteUserData(anyString())).thenReturn(result(List.of()));
        handle(true, "{\"type\":\"APPLICATION_DEAUTHORIZED\",\"data\":{\"user\":{\"id\":\"" + USER + "\"}}}");
        verify(gdpr).deleteUserData("discord:" + USER);
        assertEquals(1, count("application_deauthorized", "erased"));
    }

    @Test
    void otherEventsAreIgnored() throws Exception {
        handler(true).handle(APP, KEY, event("{\"type\":\"ENTITLEMENT_CREATE\",\"data\":{}}"));
        assertEquals(1, count("other", "ignored"));
    }
}
