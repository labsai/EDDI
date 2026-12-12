/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.IRestChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.integrations.discord.rest.RestDiscordCommands;
import ai.labs.eddi.integrations.discord.DiscordCommandRegistrar.GuildResult;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DiscordCommandRegistrar")
class DiscordCommandRegistrarTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private ChannelIntegrationConfiguration integration(String guilds) {
        var integration = new ChannelIntegrationConfiguration();
        integration.setName("a");
        var pc = DiscordChannelTypeTest.valid();
        pc.put("allowedGuildIds", guilds);
        pc.put("commandName", "ask");
        integration.setPlatformConfig(pc);
        return integration;
    }

    @Test
    @DisplayName("one single-command upsert per allowed guild, never the bulk PUT")
    void upsertsOneCommandPerGuild() throws Exception {
        DiscordApiClient api = mock(DiscordApiClient.class);
        when(api.upsertGuildCommand(any(), any(), any(), any())).thenReturn(new DiscordResponse(201, mapper.readTree("{\"id\":\"9\"}"), 0));
        var integration = integration("223456789012345678,123456789012345678");
        List<GuildResult> results = new DiscordCommandRegistrar(api).register(integration);
        assertEquals(List.of("123456789012345678", "223456789012345678"), results.stream().map(GuildResult::guildId).toList());
        assertEquals("9", results.getFirst().commandId());
        verify(api).upsertGuildCommand(eq(integration), eq(DiscordChannelTypeTest.APP), eq("123456789012345678"), any());
    }

    @Test
    @DisplayName("the command: chat input, a required message option, no global-only fields")
    void commandShape() {
        Map<String, Object> command = DiscordCommandRegistrar.command("ask");
        assertEquals("ask", command.get("name"));
        assertEquals(1, command.get("type"));
        assertFalse(command.containsKey("integration_types"));
        assertFalse(command.containsKey("contexts"));
        @SuppressWarnings("unchecked")
        Map<String, Object> option = ((List<Map<String, Object>>) command.get("options")).getFirst();
        assertEquals("message", option.get("name"));
        assertEquals(3, option.get("type"));
        assertEquals(true, option.get("required"));
    }

    @Test
    @DisplayName("a failing guild is reported and does not stop the others")
    void reportsFailuresPerGuild() throws Exception {
        DiscordApiClient api = mock(DiscordApiClient.class);
        when(api.upsertGuildCommand(any(), any(), eq("123456789012345678"), any()))
                .thenReturn(new DiscordResponse(403, mapper.readTree("{\"code\":50001}"), 50001));
        when(api.upsertGuildCommand(any(), any(), eq("223456789012345678"), any())).thenThrow(new DiscordDeliveryException("paused"));
        List<GuildResult> results = new DiscordCommandRegistrar(api).register(integration("123456789012345678,223456789012345678"));
        assertEquals(403, results.get(0).status());
        assertTrue(results.get(0).error().contains("applications.commands"));
        assertNull(results.get(0).commandId());
        assertEquals(0, results.get(1).status());
        assertEquals("paused", results.get(1).error());
    }

    @Test
    void refusesAnIntegrationWithoutApplication() {
        var integration = integration("123456789012345678");
        var pc = new HashMap<>(integration.getPlatformConfig());
        pc.remove("applicationId");
        integration.setPlatformConfig(pc);
        assertThrows(IllegalArgumentException.class, () -> new DiscordCommandRegistrar(mock(DiscordApiClient.class)).register(integration));
    }

    /**
     * {@link RestDiscordCommands}, the endpoint over the registrar: an expected
     * version that is not the current one is refused, and the version it checked is
     * the one it registers.
     */
    @Test
    @DisplayName("registration with the displayed version: refused with 409 when another version was saved, the checked version otherwise")
    void theEndpointRegistersOnlyTheExpectedVersion() throws Exception {
        IRestChannelIntegrationStore channels = mock(IRestChannelIntegrationStore.class);
        DiscordCommandRegistrar registrar = mock(DiscordCommandRegistrar.class);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(4);
        when(channels.getCurrentResourceId("ch-1")).thenReturn(current);
        var stored = integration("123456789012345678");
        stored.setChannelType("discord");
        when(channels.readChannel("ch-1", 4)).thenReturn(stored);
        when(registrar.register(stored)).thenReturn(List.of());
        var endpoint = new RestDiscordCommands(channels, mock(ResourceAccessGuard.class), registrar);

        var refused = assertThrows(ClientErrorException.class, () -> endpoint.registerCommands("ch-1", 3));
        assertEquals(409, refused.getResponse().getStatus());
        verify(registrar, never()).register(any());

        endpoint.registerCommands("ch-1", 4);
        verify(channels).readChannel("ch-1", 4);
        verify(registrar).register(stored);

        endpoint.registerCommands("ch-1", null);
        verify(registrar, times(2)).register(stored);
    }

    @Test
    @DisplayName("registration accepts the channel type in any casing, as the channel store does")
    void theEndpointAcceptsAnyChannelTypeCasing() throws Exception {
        IRestChannelIntegrationStore channels = mock(IRestChannelIntegrationStore.class);
        DiscordCommandRegistrar registrar = mock(DiscordCommandRegistrar.class);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(channels.getCurrentResourceId("ch-1")).thenReturn(current);
        var stored = integration("123456789012345678");
        stored.setChannelType("DISCORD");
        when(channels.readChannel("ch-1", 1)).thenReturn(stored);
        when(registrar.register(stored)).thenReturn(List.of());
        var endpoint = new RestDiscordCommands(channels, mock(ResourceAccessGuard.class), registrar);

        endpoint.registerCommands("ch-1", null);
        verify(registrar).register(stored);

        stored.setChannelType("slack");
        assertThrows(BadRequestException.class, () -> endpoint.registerCommands("ch-1", null));
    }
}
