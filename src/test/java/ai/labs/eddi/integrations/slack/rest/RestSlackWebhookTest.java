/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack.rest;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.slack.SlackEventHandler;
import ai.labs.eddi.integrations.slack.SlackInteractivityHandler;
import ai.labs.eddi.integrations.slack.SlackSignatureVerifier;
import ai.labs.eddi.integrations.slack.SlackWorkspaceVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestSlackWebhook}. Covers signature verification, URL
 * verification challenge, event dispatching, the interactivity endpoint, and
 * disabled/error paths.
 */
class RestSlackWebhookTest {

    private ChannelTargetRouter channelTargetRouter;
    private SlackSignatureVerifier signatureVerifier;
    private SlackEventHandler eventHandler;
    private SlackInteractivityHandler interactivityHandler;
    private ObjectMapper objectMapper;
    private SlackWorkspaceVerifier workspaceVerifier;
    private RestSlackWebhook webhook;

    @BeforeEach
    void setUp() {
        channelTargetRouter = mock(ChannelTargetRouter.class);
        signatureVerifier = mock(SlackSignatureVerifier.class);
        eventHandler = mock(SlackEventHandler.class);
        interactivityHandler = mock(SlackInteractivityHandler.class);
        objectMapper = new ObjectMapper();
        workspaceVerifier = mock(SlackWorkspaceVerifier.class);
        when(workspaceVerifier.verify(any(), any())).thenReturn(SlackWorkspaceVerifier.Outcome.VERIFIED);
        when(workspaceVerifier.workspaceOf(any()))
                .thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.REFUSED, null));

        webhook = new RestSlackWebhook(channelTargetRouter, signatureVerifier,
                eventHandler, interactivityHandler, objectMapper, workspaceVerifier);
    }

    // ─── Signature verification ───────────────────────────────────────────────

    @Nested
    @DisplayName("Signature verification")
    class SignatureVerification {

        @Test
        @DisplayName("returns 403 when signature verification fails")
        void returns403OnBadSignature() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(eq("ts"), eq("{}"), eq("bad-sig"), any()))
                    .thenReturn(false);

            Response response = webhook.handleEvents("{}", "bad-sig", "ts");

            assertEquals(403, response.getStatus());
            verifyNoInteractions(eventHandler);
        }
    }

    // ─── URL verification ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("URL verification challenge")
    class UrlVerification {

        @Test
        @DisplayName("echoes challenge for url_verification type")
        void echoesChallenge() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);

            String body = "{\"type\":\"url_verification\",\"challenge\":\"abc123\"}";

            Response response = webhook.handleEvents(body, "sig", "ts");

            assertEquals(200, response.getStatus());
            String entity = (String) response.getEntity();
            assertTrue(entity.contains("abc123"));
        }

        @Test
        @DisplayName("handles null challenge gracefully")
        void handleNullChallenge() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);

            String body = "{\"type\":\"url_verification\"}";

            Response response = webhook.handleEvents(body, "sig", "ts");

            assertEquals(200, response.getStatus());
        }
    }

    // ─── Event callback ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("Event callback")
    class EventCallback {

        @Test
        @DisplayName("delegates event_callback to eventHandler")
        void delegatesEventCallback() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);

            String body = "{\"type\":\"event_callback\",\"event_id\":\"evt-1\",\"event\":{\"type\":\"message\",\"text\":\"hello\"}}";

            Response response = webhook.handleEvents(body, "sig", "ts");

            assertEquals(200, response.getStatus());
            // No `authorizations` on this envelope, so the bot id is unknown and
            // the handler is told so rather than being given a guess.
            verify(eventHandler).handleEventAsync(eq("evt-1"), any(), isNull(), any());
        }

        @Test
        @DisplayName("answers 503 with Retry-After when the handler is at capacity, so Slack redelivers")
        void overloadedIsRetryable() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);
            when(eventHandler.handleEventAsync(eq("evt-busy"), any(), any(), any())).thenReturn(SlackEventHandler.Admission.OVERLOADED);

            String body = "{\"type\":\"event_callback\",\"event_id\":\"evt-busy\",\"event\":{\"type\":\"message\",\"text\":\"hello\"}}";

            Response response = webhook.handleEvents(body, "sig", "ts");

            assertEquals(503, response.getStatus());
            assertEquals("1", response.getHeaderString("Retry-After"));
        }

        @Test
        @DisplayName("a duplicate is still acknowledged with 200 — Slack must stop retrying it")
        void duplicateIsAcknowledged() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);
            when(eventHandler.handleEventAsync(eq("evt-dup"), any(), any(), any())).thenReturn(SlackEventHandler.Admission.DUPLICATE);

            String body = "{\"type\":\"event_callback\",\"event_id\":\"evt-dup\",\"event\":{\"type\":\"message\",\"text\":\"hello\"}}";

            assertEquals(200, webhook.handleEvents(body, "sig", "ts").getStatus());
        }

        @Test
        @DisplayName("passes this app's own user id from the envelope's authorizations")
        void passesBotUserId() {
            // Slack sends it on every event_callback, so the handler can tell a
            // message addressed to THIS bot from one that mentions somebody else
            // — without an auth.test round trip or a cache to invalidate.
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);

            String body = "{\"type\":\"event_callback\",\"event_id\":\"evt-2\","
                    + "\"authorizations\":[{\"is_bot\":false,\"user_id\":\"U-human\"},"
                    + "{\"is_bot\":true,\"user_id\":\"U-bot\"}],"
                    + "\"event\":{\"type\":\"message\",\"text\":\"hello\"}}";

            webhook.handleEvents(body, "sig", "ts");

            verify(eventHandler).handleEventAsync(eq("evt-2"), any(), eq("U-bot"), any());
        }

        @Test
        @DisplayName("a user-token authorization yields no bot id")
        void nonBotAuthorizationIsNotABotId() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);

            String body = "{\"type\":\"event_callback\",\"event_id\":\"evt-3\","
                    + "\"authorizations\":[{\"is_bot\":false,\"user_id\":\"U-human\"}],"
                    + "\"event\":{\"type\":\"message\",\"text\":\"hello\"}}";

            webhook.handleEvents(body, "sig", "ts");

            verify(eventHandler).handleEventAsync(eq("evt-3"), any(), isNull(), any());
        }

        // ─── Channel-bound verification (the pooled secret set is not enough) ───

        private static final String CHANNEL_EVENT = "{\"type\":\"event_callback\",\"event_id\":\"evt-9\","
                + "\"team_id\":\"T1\",\"event\":{\"type\":\"app_mention\",\"channel\":\"C_OWNED\","
                + "\"user\":\"U1\",\"text\":\"hi\"}}";

        private static final String DM_EVENT = "{\"type\":\"event_callback\",\"event_id\":\"evt-10\","
                + "\"team_id\":\"T1\",\"event\":{\"type\":\"message\",\"channel_type\":\"im\","
                + "\"channel\":\"D123\",\"user\":\"U1\",\"text\":\"hi\"}}";

        private void pooledCheckPasses() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret-a", "secret-b"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);
        }

        @Test
        @DisplayName("an event in an owned channel signed with ANOTHER integration's secret is rejected")
        void ownedChannelSignedByOtherIntegrationIsRejected() {
            pooledCheckPasses();
            when(channelTargetRouter.isChannelOwned("slack", "C_OWNED")).thenReturn(true);
            when(channelTargetRouter.getSigningSecretForChannel("slack", "C_OWNED")).thenReturn(Optional.of("secret-b"));
            // The request was signed with secret-a — valid for the pool, not for the owner.
            when(signatureVerifier.verifyWithSecret("ts", CHANNEL_EVENT, "sig", "secret-b")).thenReturn(false);

            Response response = webhook.handleEvents(CHANNEL_EVENT, "sig", "ts");

            assertEquals(403, response.getStatus());
            verifyNoInteractions(eventHandler);
        }

        @Test
        @DisplayName("an event in an owned channel signed by its owner is dispatched with the DECLARED workspace")
        void ownedChannelSignedByOwnerIsDispatched() {
            pooledCheckPasses();
            when(channelTargetRouter.isChannelOwned("slack", "C_OWNED")).thenReturn(true);
            when(channelTargetRouter.getSigningSecretForChannel("slack", "C_OWNED")).thenReturn(Optional.of("secret-b"));
            when(signatureVerifier.verifyWithSecret("ts", CHANNEL_EVENT, "sig", "secret-b")).thenReturn(true);
            when(channelTargetRouter.getIntegration("slack", "C_OWNED")).thenReturn(Optional.of(withTeam("T1")));

            Response response = webhook.handleEvents(CHANNEL_EVENT, "sig", "ts");

            assertEquals(200, response.getStatus());
            verify(eventHandler).handleEventAsync(eq("evt-9"), any(), isNull(),
                    eq(new SlackEventHandler.EventOrigin("T1", null, "secret-b")));
        }

        /**
         * inbound-channels-2: the editor who saves an integration types its teamId and
         * chooses its signing secret, so a validly signed event proves nothing about
         * the workspace. Only a bot token Slack issued for that workspace does.
         */
        @Test
        @DisplayName("a declared workspace the bot token does not belong to: 403, nothing dispatched")
        void declaredWorkspaceNotVouchedForIsRefused() {
            pooledCheckPasses();
            when(channelTargetRouter.isChannelOwned("slack", "C_OWNED")).thenReturn(true);
            when(channelTargetRouter.getSigningSecretForChannel("slack", "C_OWNED")).thenReturn(Optional.of("secret-b"));
            when(signatureVerifier.verifyWithSecret("ts", CHANNEL_EVENT, "sig", "secret-b")).thenReturn(true);
            var claimsVictim = withTeam("T1");
            var pc = new HashMap<>(claimsVictim.getPlatformConfig());
            pc.put("botToken", "xoxb-fixture");
            claimsVictim.setPlatformConfig(pc);
            when(channelTargetRouter.getIntegration("slack", "C_OWNED")).thenReturn(Optional.of(claimsVictim));
            when(workspaceVerifier.verify("xoxb-fixture", "T1")).thenReturn(SlackWorkspaceVerifier.Outcome.REFUSED);

            Response response = webhook.handleEvents(CHANNEL_EVENT, "sig", "ts");

            assertEquals(403, response.getStatus());
            verifyNoInteractions(eventHandler);
        }

        @Test
        @DisplayName("Slack cannot be asked: 503, so Slack redelivers; nothing dispatched")
        void workspaceCheckUnavailableIsRetryable() {
            pooledCheckPasses();
            when(channelTargetRouter.isChannelOwned("slack", "C_OWNED")).thenReturn(true);
            when(channelTargetRouter.getSigningSecretForChannel("slack", "C_OWNED")).thenReturn(Optional.of("secret-b"));
            when(signatureVerifier.verifyWithSecret("ts", CHANNEL_EVENT, "sig", "secret-b")).thenReturn(true);
            when(channelTargetRouter.getIntegration("slack", "C_OWNED")).thenReturn(Optional.of(withTeam("T1")));
            when(workspaceVerifier.verify(any(), eq("T1"))).thenReturn(SlackWorkspaceVerifier.Outcome.UNAVAILABLE);

            Response response = webhook.handleEvents(CHANNEL_EVENT, "sig", "ts");

            assertEquals(503, response.getStatus());
            verifyNoInteractions(eventHandler);
        }

        private ChannelIntegrationConfiguration teamlessWithToken(String botToken) {
            var cfg = withTeam(null);
            var pc = new HashMap<>(cfg.getPlatformConfig());
            pc.put("botToken", botToken);
            cfg.setPlatformConfig(pc);
            return cfg;
        }

        private void ownedByTeamless(String botToken) {
            pooledCheckPasses();
            when(channelTargetRouter.isChannelOwned("slack", "C_OWNED")).thenReturn(true);
            when(channelTargetRouter.getSigningSecretForChannel("slack", "C_OWNED")).thenReturn(Optional.of("secret-b"));
            when(signatureVerifier.verifyWithSecret("ts", CHANNEL_EVENT, "sig", "secret-b")).thenReturn(true);
            when(channelTargetRouter.getIntegration("slack", "C_OWNED")).thenReturn(Optional.of(teamlessWithToken(botToken)));
        }

        private static SlackWorkspaceVerifier.Workspace workspace(SlackWorkspaceVerifier.Outcome outcome, String team) {
            return new SlackWorkspaceVerifier.Workspace(outcome, team);
        }

        @Test
        @DisplayName("an owner that declares no teamId gets the workspace Slack names for its bot token, never a team-less identity")
        void teamlessIntegrationUsesTheTokensWorkspace() {
            ownedByTeamless("xoxb-own");
            when(workspaceVerifier.workspaceOf("xoxb-own")).thenReturn(workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "T1"));

            Response response = webhook.handleEvents(CHANNEL_EVENT, "sig", "ts");

            assertEquals(200, response.getStatus());
            verify(eventHandler).handleEventAsync(eq("evt-9"), any(), isNull(),
                    eq(new SlackEventHandler.EventOrigin("T1", null, "secret-b")));
        }

        @Test
        @DisplayName("an owner that declares no teamId and whose token belongs to another workspace than the event claims: 403")
        void teamlessIntegrationDoesNotTrustThePayloadTeam() {
            // Its secret signs the event, but that proves the integration, not the
            // workspace: team_id=T1 may be forged by the secret's holder to reach
            // slack:T1:U1. The token says the integration lives in TOWN.
            ownedByTeamless("xoxb-own");
            when(workspaceVerifier.workspaceOf("xoxb-own")).thenReturn(workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "TOWN"));

            Response response = webhook.handleEvents(CHANNEL_EVENT, "sig", "ts");

            assertEquals(403, response.getStatus());
            verifyNoInteractions(eventHandler);
        }

        @Test
        @DisplayName("an owner that declares no teamId and has no token Slack accepts: 403, nothing dispatched")
        void teamlessWithRefusedTokenIs403() {
            ownedByTeamless("xoxb-revoked");
            when(workspaceVerifier.workspaceOf(any())).thenReturn(workspace(SlackWorkspaceVerifier.Outcome.REFUSED, null));

            assertEquals(403, webhook.handleEvents(CHANNEL_EVENT, "sig", "ts").getStatus());

            when(channelTargetRouter.getIntegration("slack", "C_OWNED")).thenReturn(Optional.of(withTeam(null)));
            assertEquals(403, webhook.handleEvents(CHANNEL_EVENT, "sig", "ts").getStatus());
            verifyNoInteractions(eventHandler);
        }

        @Test
        @DisplayName("an owner that declares no teamId while Slack cannot be asked: 503, so Slack delivers the event again")
        void teamlessWhileSlackIsUnavailableIs503() {
            ownedByTeamless("xoxb-own");
            when(workspaceVerifier.workspaceOf("xoxb-own")).thenReturn(workspace(SlackWorkspaceVerifier.Outcome.UNAVAILABLE, null));

            assertEquals(503, webhook.handleEvents(CHANNEL_EVENT, "sig", "ts").getStatus());
            verifyNoInteractions(eventHandler);
        }

        @Test
        @DisplayName("a legacy connector, which has no integration document, takes the workspace from the channel's own token")
        void legacyConnectorUsesItsChannelsToken() {
            pooledCheckPasses();
            when(channelTargetRouter.isChannelOwned("slack", "C_OWNED")).thenReturn(true);
            when(channelTargetRouter.getSigningSecretForChannel("slack", "C_OWNED")).thenReturn(Optional.of("secret-b"));
            when(signatureVerifier.verifyWithSecret("ts", CHANNEL_EVENT, "sig", "secret-b")).thenReturn(true);
            when(channelTargetRouter.getIntegration("slack", "C_OWNED")).thenReturn(Optional.empty());
            when(channelTargetRouter.getBotToken("slack", "C_OWNED")).thenReturn("xoxb-legacy");
            when(workspaceVerifier.workspaceOf("xoxb-legacy")).thenReturn(workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "T1"));

            Response response = webhook.handleEvents(CHANNEL_EVENT, "sig", "ts");

            assertEquals(200, response.getStatus());
            verify(eventHandler).handleEventAsync(eq("evt-9"), any(), isNull(),
                    eq(new SlackEventHandler.EventOrigin("T1", null, "secret-b")));
        }

        @Test
        @DisplayName("an owned channel whose owner has no secret is rejected, not re-admitted via the pool")
        void ownedChannelWithoutSecretIsRejected() {
            pooledCheckPasses();
            when(channelTargetRouter.isChannelOwned("slack", "C_OWNED")).thenReturn(true);
            when(channelTargetRouter.getSigningSecretForChannel("slack", "C_OWNED")).thenReturn(Optional.empty());

            Response response = webhook.handleEvents(CHANNEL_EVENT, "sig", "ts");

            assertEquals(403, response.getStatus());
            verifyNoInteractions(eventHandler);
        }

        private ChannelIntegrationConfiguration withTeam(String teamId) {
            var cfg = new ChannelIntegrationConfiguration();
            cfg.setName("int-b");
            cfg.setChannelType("slack");
            var pc = new HashMap<String, String>();
            if (teamId != null) {
                pc.put("teamId", teamId);
            }
            cfg.setPlatformConfig(pc);
            return cfg;
        }

        @Test
        @DisplayName("a DM is attributed to the signing integration and its DECLARED workspace")
        void dmIsAttributedToTheSigningIntegration() {
            pooledCheckPasses();
            when(channelTargetRouter.getSigningIdentities("slack")).thenReturn(List.of(
                    new ChannelTargetRouter.SigningIdentity("int-a", "secret-a"),
                    new ChannelTargetRouter.SigningIdentity("int-b", "secret-b")));
            when(signatureVerifier.verifyWithSecret("ts", DM_EVENT, "sig", "secret-a")).thenReturn(false);
            when(signatureVerifier.verifyWithSecret("ts", DM_EVENT, "sig", "secret-b")).thenReturn(true);
            // int-b declares workspace T1 and the payload agrees → dispatched as T1.
            when(channelTargetRouter.getIntegrationByName("slack", "int-b")).thenReturn(Optional.of(withTeam("T1")));

            Response response = webhook.handleEvents(DM_EVENT, "sig", "ts");

            assertEquals(200, response.getStatus());
            verify(eventHandler).handleEventAsync(eq("evt-10"), any(), isNull(),
                    eq(new SlackEventHandler.EventOrigin("T1", "int-b", "secret-b")));
        }

        @Test
        @DisplayName("residual #1: a forged team that disagrees with the integration's declared workspace is rejected")
        void dmForgedTeamAgainstDeclaredWorkspaceIsRejected() {
            pooledCheckPasses();
            when(channelTargetRouter.getSigningIdentities("slack")).thenReturn(List.of(
                    new ChannelTargetRouter.SigningIdentity("int-b", "secret-b")));
            when(signatureVerifier.verifyWithSecret("ts", DM_EVENT, "sig", "secret-b")).thenReturn(true);
            // int-b really serves workspace T-REAL; the event forges team_id=T1.
            when(channelTargetRouter.getIntegrationByName("slack", "int-b")).thenReturn(Optional.of(withTeam("T-REAL")));

            Response response = webhook.handleEvents(DM_EVENT, "sig", "ts");

            assertEquals(403, response.getStatus());
            verifyNoInteractions(eventHandler);
        }

        @Test
        @DisplayName("residual #1: a forged team on a teamId-less integration is rejected: only the token's workspace is believed")
        void dmForgedTeamOnTeamlessIntegrationIsRejected() {
            pooledCheckPasses();
            when(channelTargetRouter.getSigningIdentities("slack")).thenReturn(List.of(
                    new ChannelTargetRouter.SigningIdentity("int-b", "secret-b")));
            when(signatureVerifier.verifyWithSecret("ts", DM_EVENT, "sig", "secret-b")).thenReturn(true);
            // int-b declares no teamId; the event's team_id=T1 (the victim's) must NOT
            // be trusted. Its token belongs to TOWN, so slack:T1:U1 is never reached.
            when(channelTargetRouter.getIntegrationByName("slack", "int-b")).thenReturn(Optional.of(teamlessWithToken("xoxb-own")));
            when(workspaceVerifier.workspaceOf("xoxb-own")).thenReturn(workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "TOWN"));

            Response response = webhook.handleEvents(DM_EVENT, "sig", "ts");

            assertEquals(403, response.getStatus());
            verifyNoInteractions(eventHandler);
        }

        @Test
        @DisplayName("a DM to a teamId-less integration is dispatched with the workspace of its token")
        void dmOnTeamlessIntegrationUsesTheTokensWorkspace() {
            pooledCheckPasses();
            when(channelTargetRouter.getSigningIdentities("slack")).thenReturn(List.of(
                    new ChannelTargetRouter.SigningIdentity("int-b", "secret-b")));
            when(signatureVerifier.verifyWithSecret("ts", DM_EVENT, "sig", "secret-b")).thenReturn(true);
            when(channelTargetRouter.getIntegrationByName("slack", "int-b")).thenReturn(Optional.of(teamlessWithToken("xoxb-own")));
            when(workspaceVerifier.workspaceOf("xoxb-own")).thenReturn(workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "T1"));

            Response response = webhook.handleEvents(DM_EVENT, "sig", "ts");

            assertEquals(200, response.getStatus());
            verify(eventHandler).handleEventAsync(eq("evt-10"), any(), isNull(),
                    eq(new SlackEventHandler.EventOrigin("T1", "int-b", "secret-b")));
        }

        @Test
        @DisplayName("a DM matching no signing identity is rejected")
        void dmMatchingNoIdentityIsRejected() {
            pooledCheckPasses();
            when(channelTargetRouter.getSigningIdentities("slack")).thenReturn(List.of(
                    new ChannelTargetRouter.SigningIdentity("int-a", "secret-a")));
            when(signatureVerifier.verifyWithSecret(any(), any(), any(), any())).thenReturn(false);

            Response response = webhook.handleEvents(DM_EVENT, "sig", "ts");

            assertEquals(403, response.getStatus());
            verifyNoInteractions(eventHandler);
        }

        @Test
        @DisplayName("returns 200 even when event is null")
        void nullEvent() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);

            String body = "{\"type\":\"event_callback\",\"event_id\":\"evt-1\"}";

            Response response = webhook.handleEvents(body, "sig", "ts");

            assertEquals(200, response.getStatus());
            verifyNoInteractions(eventHandler);
        }

        @Test
        @DisplayName("unknown type returns 200 (Slack expects it)")
        void unknownType() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);

            String body = "{\"type\":\"something_else\"}";

            Response response = webhook.handleEvents(body, "sig", "ts");

            assertEquals(200, response.getStatus());
        }
    }

    // ─── Malformed payload ────────────────────────────────────────────────────

    @Nested
    @DisplayName("Malformed payload")
    class MalformedPayload {

        @Test
        @DisplayName("returns 400 for invalid JSON")
        void invalidJson() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("secret"));
            when(signatureVerifier.verify(any(), any(), any(), any())).thenReturn(true);

            Response response = webhook.handleEvents("not json", "sig", "ts");

            assertEquals(400, response.getStatus());
        }
    }

    // ─── Interactivity endpoint ───────────────────────────────────────────────

    @Nested
    @DisplayName("Interactivity endpoint")
    class Interactivity {

        private static final String FORM_BODY = "payload=%7B%22type%22%3A%22block_actions%22%7D"; // {"type":"block_actions"}
        private static final String DECODED = "{\"type\":\"block_actions\"}";

        @BeforeEach
        void pooledSignatureValid() {
            when(signatureVerifier.isTimestampFresh("ts")).thenReturn(true);
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of("owning-secret", "other-secret"));
            when(signatureVerifier.verify(eq("ts"), any(), eq("sig"), any())).thenReturn(true);
            when(signatureVerifier.verify(eq("ts"), any(), eq("bad-sig"), any())).thenReturn(true);
        }

        @Test
        @DisplayName("nothing is decoded or parsed before the body verifies against a configured secret")
        void verifiesBeforeParsing() {
            when(signatureVerifier.verify(eq("ts"), any(), eq("forged"), any())).thenReturn(false);

            Response response = webhook.handleInteractive(FORM_BODY, "forged", "ts");

            assertEquals(403, response.getStatus());
            verify(interactivityHandler, never()).resolveSigningSecretForDecision(any());
            verify(interactivityHandler, never()).handlePayloadAsync(any());
        }

        @Test
        @DisplayName("a stale timestamp is refused before any signature is computed or anything decoded")
        void staleTimestampRefusedFirst() {
            when(signatureVerifier.isTimestampFresh("old")).thenReturn(false);

            Response response = webhook.handleInteractive(FORM_BODY, "sig", "old");

            assertEquals(403, response.getStatus());
            verify(signatureVerifier, never()).verify(any(), any(), any(), any());
            verify(interactivityHandler, never()).resolveSigningSecretForDecision(any());
        }

        @Test
        @DisplayName("no Slack signing secret configured at all: 403 before anything is decoded")
        void noSecretConfigured() {
            when(channelTargetRouter.getSigningSecrets("slack")).thenReturn(Set.of());

            Response response = webhook.handleInteractive(FORM_BODY, "sig", "ts");

            assertEquals(403, response.getStatus());
            verify(interactivityHandler, never()).resolveSigningSecretForDecision(any());
        }

        @Test
        @DisplayName("a body over eddi.slack.max-body-bytes is refused with 413, unread beyond the limit")
        void bodyTooLarge() {
            RestSlackWebhook small = new RestSlackWebhook(channelTargetRouter, signatureVerifier, eventHandler, interactivityHandler,
                    objectMapper, workspaceVerifier, 64);
            byte[] body = ("payload=" + "a".repeat(10_000)).getBytes(StandardCharsets.UTF_8);
            HttpHeaders unsized = mock(HttpHeaders.class);
            when(unsized.getLength()).thenReturn(-1);

            Response streamed = small.handleInteractive(new ByteArrayInputStream(body), unsized, "sig", "ts");
            assertEquals(413, streamed.getStatus());

            HttpHeaders declared = mock(HttpHeaders.class);
            when(declared.getLength()).thenReturn(10_008);
            InputStream untouched = mock(InputStream.class);
            assertEquals(413, small.handleInteractive(untouched, declared, "sig", "ts").getStatus());
            verifyNoInteractions(untouched);
            assertEquals(413, small.handleEvents(new ByteArrayInputStream(body), unsized, "sig", "ts").getStatus());
            verify(signatureVerifier, never()).verify(any(), any(), any(), any());
            verify(interactivityHandler, never()).resolveSigningSecretForDecision(any());
        }

        @Test
        @DisplayName("a body within the limit read from the stream reaches the signature check")
        void streamedBodyWithinLimit() {
            when(interactivityHandler.resolveSigningSecretForDecision(DECODED)).thenReturn("owning-secret");
            when(signatureVerifier.verifyWithSecret("ts", FORM_BODY, "sig", "owning-secret")).thenReturn(true);
            HttpHeaders headers = mock(HttpHeaders.class);
            when(headers.getLength()).thenReturn(FORM_BODY.length());

            Response response = webhook.handleInteractive(new ByteArrayInputStream(FORM_BODY.getBytes(StandardCharsets.UTF_8)), headers,
                    "sig", "ts");

            assertEquals(200, response.getStatus());
            verify(interactivityHandler).handlePayloadAsync(DECODED);
        }

        @Test
        @DisplayName("returns 403 + does not verify/dispatch when decision cannot be bound to an integration")
        void rejectsUnbindableDecision() {
            // Legacy/unknown decision → no owning secret → reject before any verify.
            when(interactivityHandler.resolveSigningSecretForDecision(DECODED)).thenReturn(null);

            Response response = webhook.handleInteractive(FORM_BODY, "sig", "ts");

            assertEquals(403, response.getStatus());
            verify(signatureVerifier, never()).verifyWithSecret(any(), any(), any(), any());
            verify(interactivityHandler, never()).handlePayloadAsync(any());
        }

        @Test
        @DisplayName("returns 403 + does not dispatch when signature does not match the owning secret")
        void rejectsBadSignature() {
            when(interactivityHandler.resolveSigningSecretForDecision(DECODED)).thenReturn("owning-secret");
            when(signatureVerifier.verifyWithSecret("ts", FORM_BODY, "bad-sig", "owning-secret"))
                    .thenReturn(false);

            Response response = webhook.handleInteractive(FORM_BODY, "bad-sig", "ts");

            assertEquals(403, response.getStatus());
            verify(interactivityHandler, never()).handlePayloadAsync(any());
        }

        @Test
        @DisplayName("returns 403 when signature header is absent, before decoding anything")
        void rejectsAbsentSignature() {
            Response response = webhook.handleInteractive(FORM_BODY, null, null);

            assertEquals(403, response.getStatus());
            verify(interactivityHandler, never()).resolveSigningSecretForDecision(any());
            verify(interactivityHandler, never()).handlePayloadAsync(any());
        }

        @Test
        @DisplayName("verifies raw body against the OWNING secret, then dispatches decoded payload async")
        void dispatchesDecodedPayload() {
            when(interactivityHandler.resolveSigningSecretForDecision(DECODED)).thenReturn("owning-secret");
            when(signatureVerifier.verifyWithSecret("ts", FORM_BODY, "sig", "owning-secret"))
                    .thenReturn(true);

            Response response = webhook.handleInteractive(FORM_BODY, "sig", "ts");

            assertEquals(200, response.getStatus());
            verify(interactivityHandler).handlePayloadAsync(DECODED);
        }

        @Test
        @DisplayName("returns 400 when payload param is missing (before any secret resolution)")
        void missingPayload() {
            Response response = webhook.handleInteractive("foo=bar", "sig", "ts");

            assertEquals(400, response.getStatus());
            verify(interactivityHandler, never()).resolveSigningSecretForDecision(any());
            verify(interactivityHandler, never()).handlePayloadAsync(any());
        }

        @Test
        @DisplayName("extractPayloadParam decodes the URL-encoded payload")
        void extractPayloadParamDecodes() {
            String body = "payload=%7B%22a%22%3A1%7D&other=x";
            assertEquals("{\"a\":1}", RestSlackWebhook.extractPayloadParam(body));
        }

        @Test
        @DisplayName("extractPayloadParam returns null when absent")
        void extractPayloadParamAbsent() {
            assertNull(RestSlackWebhook.extractPayloadParam("foo=bar"));
            assertNull(RestSlackWebhook.extractPayloadParam(""));
            assertNull(RestSlackWebhook.extractPayloadParam(null));
        }

        @Test
        @DisplayName("extractPayloadParam returns null for malformed percent-encoding (does not throw)")
        void extractPayloadParamMalformed() {
            // URLDecoder throws IllegalArgumentException on "%zz"; extractPayloadParam
            // now catches it and returns null rather than letting it bubble to a 500.
            assertNull(RestSlackWebhook.extractPayloadParam("payload=%zz"));
        }

        @Test
        @DisplayName("returns 400 (not 500) for a malformed URL-encoded payload")
        void malformedPayloadYields400() {
            Response response = webhook.handleInteractive("payload=%zz", "sig", "ts");

            // Malformed payload → extractPayloadParam returns null → 400 client error;
            // never reaches secret resolution or dispatch.
            assertEquals(400, response.getStatus());
            verify(interactivityHandler, never()).resolveSigningSecretForDecision(any());
            verify(interactivityHandler, never()).handlePayloadAsync(any());
        }
    }
}
