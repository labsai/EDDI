/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.integrations.discord.DiscordCommandRegistrar.GuildResult;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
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
}
