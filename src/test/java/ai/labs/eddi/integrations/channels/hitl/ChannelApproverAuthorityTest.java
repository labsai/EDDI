/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels.hitl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceGrant;
import ai.labs.eddi.configs.descriptors.model.ResourceVisibility;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.hitl.model.HitlNotifyConfig;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceContext;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import com.fasterxml.jackson.core.JsonParseException;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Agent P belongs to Alice and is shared with Bob for USE. Bob's own
 * integration lists Bob as its approver.
 */
@DisplayName("ChannelApproverAuthority — whose approver list may decide for an agent")
class ChannelApproverAuthorityTest {

    private static final String AGENT = "agent-p";
    private static final String INTEGRATION = "int-1";

    private ChannelTargetRouter router;
    private WorkspaceSettings settings;
    private IDocumentDescriptorStore descriptors;
    private UserDirectory directory;
    private DocumentDescriptor agentDescriptor;
    private DocumentDescriptor integrationDescriptor;
    private AgentConfiguration agent;
    private ChannelIntegrationConfiguration integration;
    private IAgentGroupStore groupStore;
    private IAgentStore agentStore;
    private final SpaceContext caller = mock(SpaceContext.class);

    @BeforeEach
    void setUp() throws Exception {
        router = mock(ChannelTargetRouter.class);
        settings = mock(WorkspaceSettings.class);
        when(settings.isEnforcing()).thenReturn(true);
        when(settings.admitsLegacy()).thenReturn(true);
        descriptors = mock(IDocumentDescriptorStore.class);
        directory = mock(UserDirectory.class);
        when(directory.findForAccessCheck(any())).thenReturn(Optional.empty());
        agentDescriptor = owned("alice");
        integrationDescriptor = owned("bob");
        when(descriptors.readCurrentDescriptor(AGENT)).thenReturn(agentDescriptor);
        when(descriptors.readCurrentDescriptor(INTEGRATION)).thenReturn(integrationDescriptor);
        share(AccessLevel.USE);
        agent = new AgentConfiguration();
        agentStore = mock(IAgentStore.class);
        when(agentStore.read(AGENT, 3)).thenReturn(agent);
        var current = mock(IResourceId.class);
        when(current.getVersion()).thenReturn(3);
        when(agentStore.getCurrentResourceId(AGENT)).thenReturn(current);
        groupStore = mock(IAgentGroupStore.class);
        integration = new ChannelIntegrationConfiguration();
        integration.setName("bobs-slack");
        integration.setChannelType("slack");
        when(router.resourceIdOf(integration)).thenReturn(Optional.of(INTEGRATION));
    }

    private static DocumentDescriptor owned(String owner) {
        var descriptor = new DocumentDescriptor();
        descriptor.setOwnerId(owner);
        descriptor.setSpaceId(owner == null ? null : "user:" + owner);
        descriptor.setVisibility(ResourceVisibility.privateAccess.wireName());
        return descriptor;
    }

    private void share(AccessLevel level) {
        agentDescriptor.setGrants(List.of(new ResourceGrant("user:bob", level.name(), "alice", null)));
    }

    private ChannelApproverAuthority authority(String deploymentDefault) {
        var guard = new ResourceAccessGuard(mock(SecurityIdentity.class), mock(OwnershipValidator.class), caller, settings,
                descriptors);
        return new ChannelApproverAuthority(router, guard, agentStore, groupStore, directory, descriptors, Optional.ofNullable(deploymentDefault));
    }

    private boolean mayDecide() {
        return authority(null).mayDecideForAgent(integration, AGENT, 3);
    }

    private static HitlNotifyConfig naming(String name) {
        var notify = new HitlNotifyConfig();
        var slack = new HitlNotifyConfig.Slack();
        slack.setIntegration(name);
        notify.setSlack(slack);
        return notify;
    }

    private void agentNames(String name) {
        var hitl = new AgentConfiguration.HitlConfig();
        hitl.setNotify(naming(name));
        agent.setHitlConfig(hitl);
    }

    @Test
    @DisplayName("an owner who may only USE the agent appoints nobody; one who may edit it does, until the share is gone")
    void ownerNeedsEdit() {
        assertFalse(mayDecide());
        share(AccessLevel.EDIT);
        assertTrue(mayDecide());
        agentDescriptor.setGrants(List.of());
        assertFalse(mayDecide());
    }

    @Test
    @DisplayName("the agent's own owner may")
    void agentOwner() {
        integrationDescriptor.setOwnerId("alice");
        assertTrue(mayDecide());
    }

    @Test
    @DisplayName("an edit share with a team counts for an owner whose last sign-in listed the team")
    void teamShare() {
        agentDescriptor.setGrants(List.of(new ResourceGrant("team:ops", AccessLevel.EDIT.name(), "alice", null)));
        assertFalse(mayDecide(), "nothing is known about the owner's teams");
        when(directory.findForAccessCheck("bob"))
                .thenReturn(Optional.of(new DirectoryUser("bob", "s", "bob", null, false, null, List.of("team:ops"), Instant.EPOCH, Instant.EPOCH)));
        assertTrue(mayDecide());
    }

    @Test
    @DisplayName("an agent that names the integration chose it, when its owner may use the integration")
    void namedByTheAgent() {
        agentNames("bobs-slack");
        assertFalse(mayDecide(), "a name somebody else's integration took is no choice");
        integrationDescriptor.setGrants(List.of(new ResourceGrant("user:alice", AccessLevel.USE.name(), "bob", null)));
        assertTrue(mayDecide());
        integrationDescriptor.setGrants(List.of(new ResourceGrant("team:ops", AccessLevel.USE.name(), "bob", null)));
        assertFalse(mayDecide());
        when(directory.findForAccessCheck("alice"))
                .thenReturn(
                        Optional.of(new DirectoryUser("alice", "s", "alice", null, false, null, List.of("team:ops"), Instant.EPOCH, Instant.EPOCH)));
        assertTrue(mayDecide(), "a team share counts for the agent's owner as it does for the integration's");
        agentNames("another-slack");
        assertFalse(mayDecide());
    }

    @Test
    @DisplayName("the name has to stand in the agent's current version too: taking it out withdraws the choice")
    void namedByThePausedVersionOnly() throws Exception {
        integrationDescriptor.setGrants(List.of(new ResourceGrant("user:alice", AccessLevel.USE.name(), "bob", null)));
        agentNames("bobs-slack");
        var current = mock(IResourceId.class);
        when(current.getVersion()).thenReturn(4);
        when(agentStore.getCurrentResourceId(AGENT)).thenReturn(current);
        when(agentStore.read(AGENT, 4)).thenReturn(new AgentConfiguration());
        assertFalse(mayDecide());
    }

    @Test
    @DisplayName("a name is taken when an agent or group the caller may not edit has it; the default's name in any case")
    void namesInUse() throws Exception {
        agentDescriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/aabbccddeeff112233445566?version=7"));
        when(descriptors.readDescriptors(eq("ai.labs.agent"), any(), any(), any(), anyBoolean())).thenReturn(List.of(agentDescriptor));
        agentNames("ops-slack");
        when(agentStore.read("aabbccddeeff112233445566", 7)).thenReturn(agent);
        when(caller.current()).thenReturn(CallerSpaces.of("bob", Set.of()));
        assertTrue(authority(null).isNamedByOthers("ops-slack"));
        assertFalse(authority(null).isNamedByOthers("free"));
        when(caller.current()).thenReturn(CallerSpaces.of("alice", Set.of()));
        assertFalse(authority(null).isNamedByOthers("ops-slack"), "her own agent");

        when(agentStore.read("aabbccddeeff112233445566", 7))
                .thenThrow(new ResourceStoreException("unreadable", new JsonParseException(null, "corrupt")));
        when(caller.current()).thenReturn(CallerSpaces.of("bob", Set.of()));
        assertFalse(authority(null).isNamedByOthers("free"), "one corrupt document blocks nobody's save");

        assertTrue(authority("Bobs-Slack").isDeploymentDefault(integration));
        assertFalse(authority(null).isDeploymentDefault(integration));
        when(descriptors.readDescriptors(eq("ai.labs.group"), any(), any(), any(), anyBoolean())).thenThrow(new ResourceStoreException("down"));
        assertThrows(IllegalStateException.class, () -> authority(null).isNamedByOthers("free"));
    }

    @Test
    @DisplayName("only Slack integrations can be named")
    void discordCannotBeNamed() {
        integrationDescriptor.setGrants(List.of(new ResourceGrant("user:alice", AccessLevel.USE.name(), "bob", null)));
        agentNames("bobs-slack");
        integration.setChannelType("discord");
        assertFalse(mayDecide());
        share(AccessLevel.EDIT);
        assertTrue(mayDecide());
    }

    @Test
    @DisplayName("the deployment's default integration decides for an agent that names none")
    void deploymentDefault() {
        assertTrue(authority("bobs-slack").mayDecideForAgent(integration, AGENT, 3));
        assertFalse(authority("other").mayDecideForAgent(integration, AGENT, 3));
        agentNames("another-slack");
        assertFalse(authority("bobs-slack").mayDecideForAgent(integration, AGENT, 3));
    }

    @Test
    @DisplayName("an unowned integration, which every editor may edit, decides only for an agent every editor may edit")
    void unowned() {
        integrationDescriptor.setOwnerId(null);
        integrationDescriptor.setSpaceId(null);
        assertFalse(mayDecide());
        agentDescriptor.setOwnerId(null);
        agentDescriptor.setSpaceId(null);
        assertTrue(mayDecide());
    }

    @Test
    @DisplayName("whatever cannot be read is a no")
    void failsClosed() throws Exception {
        share(AccessLevel.EDIT);
        assertFalse(authority(null).mayDecideForAgent(integration, null, 3));
        when(descriptors.readCurrentDescriptor(AGENT)).thenThrow(new ResourceNotFoundException("gone"));
        assertFalse(mayDecide(), "no descriptor");
        when(descriptors.readCurrentDescriptor(INTEGRATION)).thenThrow(new ResourceStoreException("down"));
        assertFalse(mayDecide());
        when(router.resourceIdOf(integration)).thenReturn(Optional.empty());
        assertFalse(mayDecide(), "unknown integration");
    }

    @Test
    @DisplayName("an integration from an older snapshot of the router is found by its name")
    void olderSnapshot() {
        share(AccessLevel.EDIT);
        when(router.resourceIdOf(integration)).thenReturn(Optional.empty());
        when(router.resourceIdsByName("slack", "bobs-slack")).thenReturn(List.of(INTEGRATION));
        assertTrue(mayDecide());
        when(router.resourceIdsByName("slack", "bobs-slack")).thenReturn(List.of(INTEGRATION, "int-2"));
        assertFalse(mayDecide());
    }

    @Test
    @DisplayName("a group is judged the same way")
    void group() throws Exception {
        when(descriptors.readCurrentDescriptor("group-1")).thenReturn(owned("alice"));
        var current = mock(IResourceId.class);
        when(current.getVersion()).thenReturn(5);
        when(groupStore.getCurrentResourceId("group-1")).thenReturn(current);
        when(groupStore.read("group-1", 5)).thenReturn(new AgentGroupConfiguration());
        assertFalse(authority(null).mayDecideForGroup(integration, "group-1"));
        integrationDescriptor.setOwnerId("alice");
        assertTrue(authority(null).mayDecideForGroup(integration, "group-1"));
    }

    @Test
    @DisplayName("with workspaces not enforced every list decides")
    void notEnforced() {
        when(settings.isEnforcing()).thenReturn(false);
        assertTrue(mayDecide());
    }
}
