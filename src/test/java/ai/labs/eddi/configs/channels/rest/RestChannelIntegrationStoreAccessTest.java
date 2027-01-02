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
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.secrets.VaultGrantChecker;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ServiceUnavailableException;
import io.quarkus.security.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A channel target is a standing invitation, and is gated accordingly.
 *
 * <h3>What this is defending</h3> Once a channel is configured, every inbound
 * message reaches its target as a <em>system-initiated</em> conversation, which
 * is deliberately below the USE gate. So the check has to happen when the
 * channel is written: otherwise an editor can aim a channel they control at a
 * colleague's private agent and relay its replies into a room of their
 * choosing, having never held access to it. Triggers, schedules and group
 * membership are the same shape and are checked the same way.
 *
 * <p>
 * The refusal must also land <em>before</em> the write, not after — a channel
 * that was rejected but stored is a channel that still routes.
 */
class RestChannelIntegrationStoreAccessTest {

    private static final String AGENT_ID = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String GROUP_ID = "bbbbbbbbbbbbbbbbbbbbbbbb";

    private IChannelIntegrationStore channelStore;
    private ResourceAccessGuard accessGuard;
    private RestChannelIntegrationStore store;

    @BeforeEach
    void setUp() {
        channelStore = mock(IChannelIntegrationStore.class);
        accessGuard = mock(ResourceAccessGuard.class);
        store = new RestChannelIntegrationStore(channelStore, mock(IDocumentDescriptorStore.class), accessGuard);
    }

    private static ChannelIntegrationConfiguration config(ChannelTarget.TargetType type, String targetId) {
        var target = new ChannelTarget();
        target.setName("support");
        target.setTargetId(targetId);
        target.setType(type);
        target.setTriggers(List.of("support"));

        var cfg = new ChannelIntegrationConfiguration();
        cfg.setName("My Slack Hub");
        cfg.setChannelType("slack");
        cfg.setDefaultTargetName("support");
        cfg.setTargets(List.of(target));
        return cfg;
    }

    @Test
    @DisplayName("creating a channel aimed at an agent the author cannot use is refused, and nothing is stored")
    void refusesCreateForUngrantedAgent() throws Exception {
        doThrow(new ForbiddenException("nope")).when(accessGuard).requireAgentUseAccess(AGENT_ID);

        assertThrows(ForbiddenException.class,
                () -> store.createChannel(config(ChannelTarget.TargetType.AGENT, AGENT_ID)));

        verify(channelStore, never()).create(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("updating a channel to aim at an agent the author cannot use is refused")
    void refusesUpdateForUngrantedAgent() throws Exception {
        doThrow(new ForbiddenException("nope")).when(accessGuard).requireAgentUseAccess(AGENT_ID);

        assertThrows(ForbiddenException.class,
                () -> store.updateChannel("cccccccccccccccccccccccc", 1,
                        config(ChannelTarget.TargetType.AGENT, AGENT_ID)));

        verify(channelStore, never()).update(anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("a GROUP target is checked as a group, not silently skipped")
    void checksGroupTargets() {
        // A group discussion is reachable by exactly the same route and is a guarded
        // descriptor too. Checking only AGENT targets would leave the whole GROUP
        // branch as an open door.
        doThrow(new ForbiddenException("nope")).when(accessGuard).requireUseAccess(eq(GROUP_ID), anyString());

        assertThrows(ForbiddenException.class,
                () -> store.createChannel(config(ChannelTarget.TargetType.GROUP, GROUP_ID)));

        verify(accessGuard).requireUseAccess(eq(GROUP_ID), anyString());
        verify(accessGuard, never()).requireAgentUseAccess(GROUP_ID);
    }

    private static ChannelIntegrationConfiguration slackWith(String botToken) {
        var cfg = config(ChannelTarget.TargetType.AGENT, AGENT_ID);
        cfg.setPlatformConfig(new HashMap<>(Map.of("channelId", "C0000TEST", "botToken", botToken, "signingSecret", "${vault:slack-signing}")));
        return cfg;
    }

    /**
     * A real guard over mocks: workspaces enforced, the caller a member of
     * research.
     */
    private VaultGrantChecker workspaces(boolean admin) {
        var checker = mock(VaultGrantChecker.class);
        var settings = mock(WorkspaceSettings.class);
        when(settings.isEnforcing()).thenReturn(true);
        when(accessGuard.settings()).thenReturn(settings);
        when(accessGuard.isAdmin()).thenReturn(admin);
        when(accessGuard.callerSpaces()).thenReturn(new CallerSpaces(Set.of("alice"), Set.of("team:research"), Set.of()));
        store.spaceReferenceGuard = new SpaceReferenceGuard(checker, accessGuard);
        return checker;
    }

    @Test
    @DisplayName("a credential from a space the author is not a member of is refused on create, update and copy, and nothing is stored")
    void refusesAnotherSpacesCredential() throws Exception {
        String foreign = SpaceTenants.tenantFor("team:finance");
        var checker = workspaces(false);
        when(checker.referencedTenantsOf(org.mockito.ArgumentMatchers.any())).thenReturn(Set.of(foreign));
        var config = slackWith("${vault:" + foreign + "/slack-bot}");

        var refused = assertThrows(ForbiddenException.class, () -> store.createChannel(config));
        assertTrue(refused.getMessage().contains(foreign), refused.getMessage());
        assertThrows(ForbiddenException.class, () -> store.updateChannel("cccccccccccccccccccccccc", 1, config));
        when(channelStore.read("cccccccccccccccccccccccc", 1)).thenReturn(config);
        assertThrows(ForbiddenException.class, () -> store.duplicateChannel("cccccccccccccccccccccccc", 1));

        verify(channelStore, never()).create(org.mockito.ArgumentMatchers.any());
        verify(channelStore, never()).update(anyString(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("the credentials are judged without the connection entry, which use access governs")
    void connectionEntryIsNotFollowed() throws Exception {
        var checker = workspaces(false);
        var config = slackWith("${vault:slack-bot}");
        // getPlatformConfig() answers a copy.
        var platform = new HashMap<>(config.getPlatformConfig());
        platform.put("connection", "${connection:shared-by-finance}");
        config.setPlatformConfig(platform);
        assertTrue(config.getPlatformConfig().containsKey("connection"));
        var judged = org.mockito.ArgumentCaptor.forClass(Object.class);
        when(checker.referencedTenantsOf(judged.capture())).thenReturn(Set.of("default"));

        try {
            store.createChannel(config);
        } catch (RuntimeException laterValidation) {
            // Whatever a later check makes of this document is not this test's subject.
        }

        assertTrue(judged.getValue() instanceof Map<?, ?> map && !map.containsKey("connection") && map.containsKey("botToken"),
                String.valueOf(judged.getAllValues()));
    }

    @Test
    @DisplayName("a member's own space, the deployment-wide vault and an administrator pass the space check")
    void membersAndAdministratorsPass() throws Exception {
        String foreign = SpaceTenants.tenantFor("team:finance");
        var checker = workspaces(false);
        when(checker.referencedTenantsOf(org.mockito.ArgumentMatchers.any())).thenReturn(Set.of(SpaceTenants.tenantFor("team:research"), "default"));
        assertCreated(slackWith("${vault:" + SpaceTenants.tenantFor("team:research") + "/slack-bot}"));
        verify(checker, org.mockito.Mockito.atLeastOnce()).referencedTenantsOf(org.mockito.ArgumentMatchers.any());

        var asAdmin = workspaces(true);
        when(asAdmin.referencedTenantsOf(org.mockito.ArgumentMatchers.any())).thenReturn(Set.of(foreign));
        assertCreated(slackWith("${vault:" + foreign + "/slack-bot}"));
    }

    @Test
    @DisplayName("a copy below EDIT has no stored bot token; the owner's has")
    void duplicateBelowEditDropsTheToken() throws Exception {
        String source = "dddddddddddddddddddddddd";
        String token = "xoxb-literal-0123456789-abcdef";
        for (boolean edit : new boolean[]{false, true}) {
            var created = mock(IResourceStore.IResourceId.class);
            when(created.getId()).thenReturn("cccccccccccccccccccccccc");
            when(created.getVersion()).thenReturn(1);
            clearInvocations(channelStore);
            when(channelStore.create(any())).thenReturn(created);
            when(channelStore.read(source, 1)).thenReturn(slackWith(token));
            when(accessGuard.hasAccess(source, AccessLevel.EDIT)).thenReturn(edit);

            assertEquals(201, store.duplicateChannel(source, 1).getStatus());

            verify(channelStore).create(argThat((ChannelIntegrationConfiguration copy) -> (edit ? token : "")
                    .equals(copy.getPlatformConfig().get("botToken"))));
        }
    }

    @Test
    @DisplayName("a copy its type does not accept without the credential says that the credential was left out")
    void duplicateThatNeedsTheCredential() throws Exception {
        String source = "dddddddddddddddddddddddd";
        var webhook = config(ChannelTarget.TargetType.AGENT, AGENT_ID);
        webhook.setChannelType("webhook");
        webhook.setPlatformConfig(new HashMap<>(Map.of("channelId", "hook-1", "signingSecret", "literal-webhook-secret-0123456789abcdef")));
        when(channelStore.read(source, 1)).thenReturn(webhook);

        var refused = assertThrows(BadRequestException.class, () -> store.duplicateChannel(source, 1));

        assertTrue(refused.getMessage().contains("stores a credential in plain text"), refused.getMessage());
        verify(channelStore, never()).create(any());
    }

    private void assertCreated(ChannelIntegrationConfiguration config) throws Exception {
        org.mockito.Mockito.clearInvocations(channelStore);
        when(channelStore.create(org.mockito.ArgumentMatchers.any())).thenReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return "cccccccccccccccccccccccc";
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        });

        assertEquals(201, store.createChannel(config).getStatus());

        verify(channelStore).create(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("a permitted target reaches the store")
    void allowsPermittedTarget() throws Exception {
        when(channelStore.create(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new IResourceStore.IResourceId() {
                    @Override
                    public String getId() {
                        return "cccccccccccccccccccccccc";
                    }

                    @Override
                    public Integer getVersion() {
                        return 1;
                    }
                });

        store.createChannel(config(ChannelTarget.TargetType.AGENT, AGENT_ID));

        verify(accessGuard).requireAgentUseAccess(AGENT_ID);
        verify(channelStore).create(org.mockito.ArgumentMatchers.any());
    }
    @Test
    @DisplayName("duplicating a channel re-checks USE on its targets, as a create does")
    void refusesDuplicateForUngrantedAgent() throws Exception {
        String sourceId = "dddddddddddddddddddddddd";
        when(channelStore.getCurrentResourceId(sourceId)).thenReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return sourceId;
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        });
        when(channelStore.read(sourceId, 1)).thenReturn(config(ChannelTarget.TargetType.AGENT, AGENT_ID));
        doThrow(new ForbiddenException("nope")).when(accessGuard).requireAgentUseAccess(AGENT_ID);

        assertThrows(ForbiddenException.class, () -> store.duplicateChannel(sourceId, 1));

        verify(channelStore, never()).create(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("binding a channelId a deployed agent's legacy connector serves is refused")
    void refusesLegacyConnectorTakeover() throws Exception {
        var router = mock(ChannelTargetRouter.class);
        when(router.isServedByLegacyConnector("slack", "C0LEGACY")).thenReturn(true);
        var withRouter = new RestChannelIntegrationStore(channelStore, mock(IDocumentDescriptorStore.class), accessGuard, null, router);
        var cfg = config(ChannelTarget.TargetType.AGENT, AGENT_ID);
        cfg.setPlatformConfig(new HashMap<>(Map.of("channelId", "C0LEGACY")));

        var e = assertThrows(BadRequestException.class, () -> withRouter.createChannel(cfg));
        assertTrue(e.getMessage().contains("legacy channel connector"), e.getMessage());

        verify(channelStore, never()).create(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("a legacy-connector check that cannot read the deployments refuses the save")
    void unverifiableLegacyConnectorCheckRefusesTheSave() throws Exception {
        var router = mock(ChannelTargetRouter.class);
        when(router.isServedByLegacyConnector("slack", "C0UNKNOWN")).thenThrow(new IllegalStateException("deployments unreadable"));
        var withRouter = new RestChannelIntegrationStore(channelStore, mock(IDocumentDescriptorStore.class), accessGuard, null, router);
        var cfg = config(ChannelTarget.TargetType.AGENT, AGENT_ID);
        cfg.setPlatformConfig(new HashMap<>(Map.of("channelId", "C0UNKNOWN")));

        assertThrows(ServiceUnavailableException.class, () -> withRouter.createChannel(cfg));

        verify(channelStore, never()).create(org.mockito.ArgumentMatchers.any());
    }
}
