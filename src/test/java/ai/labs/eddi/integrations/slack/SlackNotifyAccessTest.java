/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.hitl.model.HitlNotifyConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("SlackNotifyAccess — the owner of an agent or group needs USE on the Slack integration it names")
class SlackNotifyAccessTest {

    private ChannelTargetRouter router;
    private ResourceAccessGuard guard;
    private WorkspaceSettings settings;
    private IDocumentDescriptorStore descriptors;
    private SlackNotifyAccess access;
    private ChannelIntegrationConfiguration integration;

    @BeforeEach
    void setUp() throws Exception {
        router = mock(ChannelTargetRouter.class);
        guard = mock(ResourceAccessGuard.class);
        settings = mock(WorkspaceSettings.class);
        descriptors = mock(IDocumentDescriptorStore.class);
        when(settings.isEnforcing()).thenReturn(true);
        access = new SlackNotifyAccess(router, guard, settings, descriptors);
        integration = new ChannelIntegrationConfiguration();
        integration.setName("ops-slack");
        when(router.resourceIdOf(integration)).thenReturn(Optional.of("int-1"));
        var agentDescriptor = new DocumentDescriptor();
        agentDescriptor.setOwnerId("alice");
        when(descriptors.readCurrentDescriptor("agent-1")).thenReturn(agentDescriptor);
    }

    private static HitlNotifyConfig naming(String name) {
        var notify = new HitlNotifyConfig();
        var slack = new HitlNotifyConfig.Slack();
        slack.setIntegration(name);
        notify.setSlack(slack);
        return notify;
    }

    @Test
    @DisplayName("pause time: the agent's owner, not the caller, is checked against the resolved integration's id")
    void ownerChecked() {
        when(guard.principalMayUse("int-1", "alice")).thenReturn(true);
        assertTrue(access.ownerMayUse("agent-1", integration));

        when(guard.principalMayUse("int-1", "alice")).thenReturn(false);
        assertFalse(access.ownerMayUse("agent-1", integration));
    }

    @Test
    @DisplayName("pause time fails closed: an integration the router cannot name, or an unreadable owner")
    void failsClosed() throws Exception {
        when(guard.principalMayUse(anyString(), anyString())).thenReturn(true);
        when(router.resourceIdOf(integration)).thenReturn(Optional.empty());
        assertFalse(access.ownerMayUse("agent-1", integration));

        when(router.resourceIdOf(integration)).thenReturn(Optional.of("int-1"));
        when(descriptors.readCurrentDescriptor("agent-1")).thenThrow(new IResourceStore.ResourceStoreException("down"));
        assertFalse(access.ownerMayUse("agent-1", integration));
        assertFalse(access.ownerMayUse(null, integration));
    }

    @Test
    @DisplayName("enforcement off: everything is admitted and nothing is looked up")
    void enforcementOff() {
        when(settings.isEnforcing()).thenReturn(false);

        assertTrue(access.ownerMayUse("agent-1", integration));
        access.requireUseAtSave(naming("ops-slack"));

        verifyNoInteractions(guard, descriptors);
        verify(router, never()).resourceIdsByName(any(), any());
    }

    @Test
    @DisplayName("save time: every integration carrying the name is checked, and a refusal is a 403")
    void saveChecksEveryMatch() {
        when(router.resourceIdsByName("slack", "ops-slack")).thenReturn(List.of("int-1", "int-2"));
        doThrow(new ForbiddenException("no")).when(guard).requireUseAccess("int-2", "Slack channel integration");

        assertThrows(ForbiddenException.class, () -> access.requireUseAtSave(naming("ops-slack")));
        verify(guard).requireUseAccess("int-1", "Slack channel integration");
    }

    @Test
    @DisplayName("save time: a name that matches no integration yet, or no notify.slack at all, is accepted")
    void saveAcceptsUnmatchedName() {
        when(router.resourceIdsByName("slack", "future")).thenReturn(List.of());

        access.requireUseAtSave(naming("future"));
        access.requireUseAtSave(null);
        access.requireUseAtSave(new HitlNotifyConfig());

        verify(guard, never()).requireUseAccess(anyString(), anyString());
    }
}
