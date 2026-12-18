/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.Call;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DiscordApplicationProof")
class DiscordApplicationProofTest {

    private static final String APP = DiscordChannelTypeTest.APP;
    private static final String GUILD = DiscordChannelTypeTest.GUILD;
    private static final String CHANNEL = DiscordChannelTypeTest.CHANNEL;
    private static final String KEY = "ab".repeat(32);
    private static final Function<URI, ResolvedCredential> TOKEN = uri -> new ResolvedCredential("Authorization", "Bot t");

    private final ObjectMapper mapper = new ObjectMapper();
    private DiscordRestTransport transport;
    private DiscordApplicationProof proof;

    @BeforeEach
    void setUp() {
        transport = mock(DiscordRestTransport.class);
        proof = new DiscordApplicationProof(transport);
    }

    private DiscordResponse json(int status, String body) throws Exception {
        return new DiscordResponse(status, mapper.readTree(body), 0);
    }

    private void application(DiscordResponse response) {
        when(transport.send(argThat((Call c) -> c != null && "/applications/@me".equals(c.path())), any())).thenReturn(response);
    }

    private void channel(DiscordResponse response) {
        when(transport.send(argThat((Call c) -> c != null && ("/channels/" + CHANNEL).equals(c.path())), any())).thenReturn(response);
    }

    private List<String> prove() {
        return proof.prove(DiscordChannelTypeTest.valid(), TOKEN);
    }

    @Test
    @DisplayName("passes when the token's application, key and channel all match")
    void passes() throws Exception {
        application(json(200, "{\"id\":\"" + APP + "\",\"verify_key\":\"" + KEY.toUpperCase() + "\"}"));
        channel(json(200, "{\"id\":\"" + CHANNEL + "\",\"type\":0,\"guild_id\":\"" + GUILD + "\"}"));
        assertEquals(List.of(), prove());
        assertEquals("discord", proof.channelType());
    }

    @Test
    @DisplayName("a token of another application is refused")
    void anotherApplicationsToken() throws Exception {
        application(json(200, "{\"id\":\"999999999999999999\",\"verify_key\":\"" + KEY + "\"}"));
        assertTrue(prove().getFirst().contains("another Discord application"));
        verify(transport, never()).send(argThat((Call c) -> c != null && c.path().startsWith("/channels/")), any());
    }

    @Test
    @DisplayName("a public key that is not the application's verify_key is refused")
    void wrongPublicKey() throws Exception {
        application(json(200, "{\"id\":\"" + APP + "\",\"verify_key\":\"" + "cd".repeat(32) + "\"}"));
        assertTrue(prove().getFirst().contains("publicKey is not application"));
    }

    @Test
    void aRefusedTokenIsReported() throws Exception {
        application(json(401, "{\"message\":\"401: Unauthorized\",\"code\":0}"));
        assertTrue(prove().getFirst().contains("refused the bot token"));
    }

    @Test
    @DisplayName("Discord unreachable refuses the save rather than storing an unproven key")
    void unreachableRefuses() {
        when(transport.send(any(), any())).thenThrow(new DiscordDeliveryException("down"));
        assertTrue(prove().getFirst().contains("Please retry"));
    }

    @Test
    void aChannelOutsideTheAllowedGuildsIsRefused() throws Exception {
        application(json(200, "{\"id\":\"" + APP + "\",\"verify_key\":\"" + KEY + "\"}"));
        channel(json(200, "{\"id\":\"" + CHANNEL + "\",\"type\":0,\"guild_id\":\"223456789012345678\"}"));
        assertTrue(prove().getFirst().contains("not in one of platformConfig.allowedGuildIds"));
    }

    @Test
    void aForumChannelIsRefused() throws Exception {
        application(json(200, "{\"id\":\"" + APP + "\",\"verify_key\":\"" + KEY + "\"}"));
        channel(json(200, "{\"id\":\"" + CHANNEL + "\",\"type\":15,\"guild_id\":\"" + GUILD + "\"}"));
        assertTrue(prove().getFirst().contains("not a text channel"));
    }

    @Test
    void anInvisibleChannelIsRefused() throws Exception {
        application(json(200, "{\"id\":\"" + APP + "\",\"verify_key\":\"" + KEY + "\"}"));
        channel(json(404, "{\"code\":10003}"));
        assertTrue(prove().getFirst().contains("cannot see channel"));
    }

    @Test
    @DisplayName("the calls carry the connection's credential function")
    void usesTheGivenCredential() throws Exception {
        application(json(200, "{\"id\":\"" + APP + "\",\"verify_key\":\"" + KEY + "\"}"));
        channel(json(200, "{\"id\":\"" + CHANNEL + "\",\"type\":0,\"guild_id\":\"" + GUILD + "\"}"));
        proof.prove(Map.copyOf(DiscordChannelTypeTest.valid()), TOKEN);
        verify(transport).send(argThat((Call c) -> c != null && "/applications/@me".equals(c.path())), argThat(f -> f == TOKEN));
    }
}
