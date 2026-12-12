/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTypeRegistry;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B-d2: SlackWorkspaceVerifier honours a declared teamId when the integration's
 * bot token belongs to that workspace, but the editor also chooses the token,
 * and a vault reference is only a name. Declaring another integration's
 * workspace, or naming its token reference, needs edit access to it.
 */
@DisplayName("Slack integrations — a workspace or token reference of an integration you cannot edit is refused")
class RestChannelIntegrationStoreSlackWorkspaceTest {

    private static final String VICTIM_ID = "aabbccddeeff112233445566";
    private static final String MALLORY_ID = "ddeeff001122334455667788";

    private IChannelIntegrationStore channelStore;
    private ResourceAccessGuard accessGuard;
    private DocumentDescriptor victimDescriptor;
    private RestChannelIntegrationStore sut;

    @BeforeEach
    void setUp() throws Exception {
        channelStore = mock(IChannelIntegrationStore.class);
        IDocumentDescriptorStore descriptorStore = mock(IDocumentDescriptorStore.class);
        victimDescriptor = new DocumentDescriptor();
        victimDescriptor.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/" + VICTIM_ID + "?version=1"));
        when(descriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                .thenReturn(List.of(victimDescriptor));
        var victim = slack("victim", "CVICTIM01", "TVICTIM01", "${vault:slack-bot-token}");
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(victim);
        when(channelStore.create(any())).thenReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return "ccddee00112233445566aabb";
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        });
        accessGuard = mock(ResourceAccessGuard.class);
        var credentials = mock(ChannelConnectionCredentials.class);
        when(credentials.validateForSave(any(), anyMap())).thenReturn(List.of());
        sut = new RestChannelIntegrationStore(channelStore, descriptorStore, accessGuard, null, null, null, ChannelTypeRegistry.builtIns(),
                credentials);
    }

    private static ChannelIntegrationConfiguration slack(String name, String channelId, String teamId, String botToken) {
        var cfg = new ChannelIntegrationConfiguration();
        cfg.setName(name);
        cfg.setChannelType("slack");
        Map<String, String> pc = new HashMap<>();
        pc.put("channelId", channelId);
        pc.put("signingSecret", "${vault:" + name + "-signing}");
        if (teamId != null) {
            pc.put("teamId", teamId);
        }
        if (botToken != null) {
            pc.put("botToken", botToken);
        }
        cfg.setPlatformConfig(pc);
        var target = new ChannelTarget();
        target.setName("default");
        target.setTargetId("agent-abc");
        target.setType(ChannelTarget.TargetType.AGENT);
        cfg.setTargets(List.of(target));
        cfg.setDefaultTargetName("default");
        return cfg;
    }

    @Test
    @DisplayName("declaring another integration's workspace without edit access to it: 400, nothing stored")
    void foreignWorkspaceRefused() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class,
                () -> sut.createChannel(slack("mallory", "CMALLORY01", "TVICTIM01", "${vault:mallory-bot}")));

        assertTrue(refused.getMessage().contains("platformConfig.teamId"), refused.getMessage());
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("naming another integration's bot-token reference without edit access to it: 400, nothing stored")
    void foreignTokenReferenceRefused() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        assertThrows(BadRequestException.class, () -> sut.createChannel(slack("mallory", "CMALLORY01", null, "${vault:slack-bot-token}")));
        verify(channelStore, never()).create(any());
    }

    /**
     * The vault resolves each of these to the victim's token: the legacy prefix,
     * the default tenant written out, and a reference inside a longer value (the
     * resolver expands references anywhere in it). The teamId is one no integration
     * declares, so only the token check can refuse them.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"${eddivault:slack-bot-token}", "${vault:default/slack-bot-token}", "${eddivault:default/slack-bot-token}",
            "${vault:empty-secret}${vault:slack-bot-token}", "xoxb-${vault:slack-bot-token}"})
    @DisplayName("another spelling of another integration's bot-token reference, without edit access to it: 400, nothing stored")
    void aliasOfForeignTokenReferenceRefused(String botToken) throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class,
                () -> sut.createChannel(slack("mallory", "CMALLORY01", "TUNCLAIMED01", botToken)));

        assertTrue(refused.getMessage().contains("platformConfig.botToken"), refused.getMessage());
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("the same key name in another tenant is another secret, and is saved")
    void sameKeyNameOtherTenantAllowed() {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        assertDoesNotThrow(() -> sut.createChannel(slack("other", "COTHER01", "TOTHER01", "${vault:other/slack-bot-token}")));
    }

    @Test
    @DisplayName("an update that declares another integration's workspace without edit access to it: 400, nothing stored")
    void updateToForeignWorkspaceRefused() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class,
                () -> sut.updateChannel(MALLORY_ID, 1, null, slack("mallory", "CMALLORY01", "TVICTIM01", "${vault:mallory-bot}")));

        assertTrue(refused.getMessage().contains("platformConfig.teamId"), refused.getMessage());
        verify(channelStore, never()).update(any(), any(), any());
    }

    @Test
    @DisplayName("duplicating an integration you may view but not edit, which keeps its workspace and token: 400, nothing stored")
    void duplicateOfForeignIntegrationRefused() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class, () -> sut.duplicateChannel(VICTIM_ID, 1));

        assertTrue(refused.getMessage().contains("platformConfig.teamId"), refused.getMessage());
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("the same team's second channel integration (edit access to the first) is saved")
    void ownWorkspaceAllowed() {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);

        assertDoesNotThrow(() -> sut.createChannel(slack("victim-sales", "CVICTIM02", "TVICTIM01", "${vault:slack-bot-token}")));
    }

    @Test
    @DisplayName("an unrelated workspace and token are saved")
    void unrelatedAllowed() {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        assertDoesNotThrow(() -> sut.createChannel(slack("other", "COTHER01", "TOTHER01", "${vault:other-bot}")));
    }
}
