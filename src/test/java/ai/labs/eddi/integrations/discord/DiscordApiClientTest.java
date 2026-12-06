/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.discord.DiscordApiClient.InteractionRef;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.Call;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DiscordApiClient")
class DiscordApiClientTest {

    private static final String APP = DiscordChannelTypeTest.APP;
    private static final String CHANNEL = DiscordChannelTypeTest.CHANNEL;

    private DiscordRestTransport transport;
    private ChannelConnectionCredentials credentials;
    private DiscordApiClient api;
    private ChannelIntegrationConfiguration integration;

    @BeforeEach
    void setUp() {
        transport = mock(DiscordRestTransport.class);
        credentials = mock(ChannelConnectionCredentials.class);
        when(transport.send(any(), any())).thenReturn(new DiscordResponse(200, MissingNode.getInstance(), 0));
        api = new DiscordApiClient(transport, credentials);
        integration = new ChannelIntegrationConfiguration();
        integration.setName("a");
        integration.setChannelType("discord");
        integration.setPlatformConfig(DiscordChannelTypeTest.valid());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sentBody() {
        var captor = ArgumentCaptor.forClass(Call.class);
        verify(transport).send(captor.capture(), any());
        return (Map<String, Object>) captor.getValue().jsonBody();
    }

    @Test
    @DisplayName("a channel message parses no mentions, so agent output cannot ping @everyone")
    void createMessageParsesNoMentions() {
        api.createMessage(integration, CHANNEL, "@everyone look");
        Map<String, Object> body = sentBody();
        assertEquals("@everyone look", body.get("content"));
        assertEquals(Map.of("parse", List.of()), body.get("allowed_mentions"));
    }

    @Test
    void followupsAndEditsParseNoMentionsEither() {
        InteractionRef ref = new InteractionRef(APP, "333333333333333333", "tok");
        api.followup(integration, ref, "x", true);
        Map<String, Object> body = sentBody();
        assertEquals(Map.of("parse", List.of()), body.get("allowed_mentions"));
        assertEquals(DiscordApiClient.FLAG_EPHEMERAL, body.get("flags"));
    }

    @Test
    @DisplayName("interaction calls send no bot token; bot calls resolve it through the integration's connection")
    void credentialPerCallKind() {
        InteractionRef ref = new InteractionRef(APP, "333333333333333333", "tok");
        api.editOriginal(integration, ref, "x");
        verify(transport).send(any(), isNull());
        var credentialCaptor = ArgumentCaptor.forClass(Function.class);
        api.createMessage(integration, CHANNEL, "x");
        verify(transport, times(2)).send(any(), credentialCaptor.capture());
        @SuppressWarnings("unchecked")
        Function<URI, ResolvedCredential> botToken = credentialCaptor.getAllValues().get(1);
        URI uri = URI.create("https://discord.com/api/v10/channels/" + CHANNEL + "/messages");
        when(credentials.resolve(integration, uri)).thenReturn(new ResolvedCredential("Authorization", "Bot t"));
        assertEquals("Bot t", botToken.apply(uri).headerValue());
        when(credentials.resolve(integration, uri)).thenThrow(new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, "no"));
        assertThrows(DiscordDeliveryException.class, () -> botToken.apply(uri));
    }

    @Test
    @DisplayName("the breaker key is the channel, not the display name")
    void breakerKeyIsTheChannel() {
        assertEquals("channel:" + CHANNEL, DiscordApiClient.breakerKey(integration));
        integration.setName("renamed");
        assertEquals("channel:" + CHANNEL, DiscordApiClient.breakerKey(integration));
    }

    @Test
    @DisplayName("a thread name is one line, without mention syntax, at most 100 characters")
    void threadNames() {
        assertEquals("hi everyone", DiscordApiClient.threadName("hi\n@everyone"));
        assertEquals("user123 role", DiscordApiClient.threadName("<@user123> <@&role>").replace("&", ""));
        assertEquals("EDDI", DiscordApiClient.threadName("  "));
        String longName = DiscordApiClient.threadName("x".repeat(300));
        assertEquals(100, longName.length());
        assertTrue(longName.endsWith("…"));
        String emoji = DiscordApiClient.threadName("😀".repeat(80));
        assertTrue(emoji.length() <= 100);
        assertFalse(Character.isHighSurrogate(emoji.charAt(emoji.length() - 2)));
    }

    @Test
    @DisplayName("an interaction reference never prints its token and refuses one that is not URL-safe")
    void interactionRef() {
        InteractionRef ref = new InteractionRef(APP, "333333333333333333", "secret-token");
        assertFalse(ref.toString().contains("secret-token"));
        assertThrows(IllegalArgumentException.class, () -> new InteractionRef(APP, "333333333333333333", "a/b"));
        assertThrows(IllegalArgumentException.class, () -> new InteractionRef(APP, "333333333333333333", null));
        assertThrows(IllegalArgumentException.class, () -> new InteractionRef("x", "333333333333333333", "t"));
    }

    @Test
    void messageBodyOmitsZeroFlags() {
        assertNull(DiscordApiClient.messageBody("x", 0).get("flags"));
    }
}
