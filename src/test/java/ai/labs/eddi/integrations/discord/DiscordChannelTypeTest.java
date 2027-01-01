/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.integrations.channels.ChannelTypeDescriptor;
import ai.labs.eddi.integrations.channels.ChannelTypeRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DiscordChannelType")
class DiscordChannelTypeTest {

    static final String APP = "111222333444555666";
    static final String GUILD = "123456789012345678";
    static final String CHANNEL = "987654321098765432";

    private final DiscordChannelType type = new DiscordChannelType();

    static Map<String, String> valid() {
        Map<String, String> pc = new HashMap<>();
        pc.put("applicationId", APP);
        pc.put("publicKey", "ab".repeat(32));
        pc.put("connection", "discord-bot");
        pc.put("allowedGuildIds", GUILD);
        pc.put("channelId", CHANNEL);
        return pc;
    }

    private List<String> errors(Map<String, String> pc) {
        return ChannelTypeRegistry.validatePlatformConfig(type, pc);
    }

    @Test
    void validConfigurationPasses() {
        assertEquals(List.of(), errors(valid()));
    }

    @Test
    void isConnectionBackedWithStaticAuthAndTheDiscordOrigin() {
        assertTrue(type.connectionBacked());
        assertEquals(Set.of(AuthType.STATIC), type.acceptedConnectionAuthTypes());
        assertEquals(Optional.of(URI.create("https://discord.com")), type.apiOrigin());
        assertFalse(type.supportsObserveMode());
        assertFalse(type.applicationIdIsConnectionClientId());
        new ChannelTypeRegistry(List.of(type));
    }

    @Test
    @DisplayName("allowedGuildIds is required and fails closed")
    void allowedGuildIdsRequired() {
        var pc = valid();
        pc.remove("allowedGuildIds");
        assertTrue(errors(pc).stream().anyMatch(e -> e.contains("allowedGuildIds is required")));
        pc.put("allowedGuildIds", " ");
        assertTrue(errors(pc).stream().anyMatch(e -> e.contains("allowedGuildIds is required")));
        pc.put("allowedGuildIds", GUILD + ",not-a-guild");
        assertTrue(errors(pc).stream().anyMatch(e -> e.contains("comma-separated list of server ids")));
        assertEquals(Set.of(), DiscordChannelType.allowedGuilds(pc));
    }

    @Test
    void allowedGuildsParsesALists() {
        var pc = valid();
        pc.put("allowedGuildIds", GUILD + " , 223456789012345678");
        assertEquals(List.of(), errors(pc));
        assertEquals(Set.of(GUILD, "223456789012345678"), DiscordChannelType.allowedGuilds(pc));
        assertEquals(Set.of(), DiscordChannelType.allowedGuilds(null));
    }

    @Test
    void snowflakesAreChecked() {
        for (String key : List.of("applicationId", "channelId")) {
            for (String bad : List.of("12345", "abc", "0123456789012345678", "123456789012345678901", "@app:1")) {
                var pc = valid();
                pc.put(key, bad);
                assertFalse(errors(pc).isEmpty(), key + "=" + bad);
            }
        }
        var pc = valid();
        pc.put("hitlApproverUserIds", "222222222222222222,x");
        assertTrue(errors(pc).stream().anyMatch(e -> e.contains("hitlApproverUserIds")));
        pc.put("hitlApproverUserIds", "222222222222222222,333333333333333333");
        assertEquals(List.of(), errors(pc));
    }

    @Test
    void publicKeyMustBe64Hex() {
        for (String bad : List.of("ab".repeat(31), "ab".repeat(33), "zz".repeat(32), "")) {
            var pc = valid();
            pc.put("publicKey", bad);
            assertTrue(errors(pc).stream().anyMatch(e -> e.contains("publicKey is required")), bad);
        }
        var pc = valid();
        pc.put("publicKey", "AB".repeat(32));
        assertEquals(List.of(), errors(pc));
        assertEquals("ab".repeat(32), DiscordChannelType.publicKey(pc));
    }

    @Test
    @DisplayName("D1 is channel-bound: no channelId is refused")
    void channelIdRequired() {
        var pc = valid();
        pc.remove("channelId");
        assertTrue(errors(pc).stream().anyMatch(e -> e.contains("channelId is required")));
    }

    @Test
    void commandNameIsLowerCase1To32() {
        for (String bad : List.of("Eddi", "a".repeat(33), "with space", "ünï")) {
            var pc = valid();
            pc.put("commandName", bad);
            assertTrue(errors(pc).stream().anyMatch(e -> e.contains("commandName")), bad);
        }
        var pc = valid();
        pc.put("commandName", "ask-bot_2");
        assertEquals(List.of(), errors(pc));
        assertEquals("ask-bot_2", DiscordChannelType.commandName(pc));
        assertEquals("eddi", DiscordChannelType.commandName(valid()));
    }

    @Test
    void onlyInteractionsModeIsAccepted() {
        var pc = valid();
        pc.put("mode", "interactions");
        assertEquals(List.of(), errors(pc));
        pc.put("mode", "gateway");
        assertTrue(errors(pc).stream().anyMatch(e -> e.contains("not available yet")));
        pc.put("mode", "other");
        assertTrue(errors(pc).stream().anyMatch(e -> e.contains("must be 'interactions'")));
    }

    @Test
    @DisplayName("a pasted bot token or a vault reference in platformConfig is refused")
    void secretsAreRefused() {
        var pc = valid();
        pc.put("botToken", "x");
        assertTrue(errors(pc).stream().anyMatch(e -> e.contains("botToken is not a discord setting")));
        pc = valid();
        pc.put("publicKey", "${vault:k}");
        assertFalse(errors(pc).isEmpty());
        pc = valid();
        pc.remove("connection");
        assertTrue(errors(pc).stream().anyMatch(e -> e.contains("requires platformConfig.connection")));
    }

    @Test
    @DisplayName("routed by channelId only, never by an application key")
    void routingKeys() {
        assertEquals(List.of(CHANNEL), type.routingKeys(null, valid()));
        var pc = valid();
        pc.remove("channelId");
        assertEquals(List.of(), type.routingKeys(null, pc));
        assertFalse(type.routingKeys("id", valid()).stream().anyMatch(k -> k.startsWith(ChannelTypeDescriptor.APPLICATION_KEY_PREFIX)));
        assertEquals(Optional.of(APP), type.applicationId(valid()));
        pc.put("applicationId", "nope");
        assertEquals(Optional.empty(), type.applicationId(pc));
    }
}
