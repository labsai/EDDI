/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * The startup warning that names agents whose {@code ${caller:token}} calls
 * will be refused — {@link CallerTokenChainStartupCheck}.
 */
class CallerTokenChainStartupCheckTest {

    private static final String LEGACY = "0000000000000000000000a1";
    private static final String CURRENT = "0000000000000000000000a2";

    private CallerTokenChainPolicy policy;
    private IDocumentDescriptorStore descriptorStore;
    private IAgentStore agentStore;
    private CallerTokenChainStartupCheck check;

    @BeforeEach
    void setUp() throws Exception {
        policy = mock(CallerTokenChainPolicy.class);
        descriptorStore = mock(IDocumentDescriptorStore.class);
        agentStore = mock(IAgentStore.class);
        check = new CallerTokenChainStartupCheck(policy, descriptorStore, agentStore);
    }

    private void agent(String id, int version, String name, boolean releasesNothing) throws Exception {
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(id);
        when(current.getVersion()).thenReturn(version);
        when(agentStore.getCurrentResourceId(id)).thenReturn(current);
        var config = new AgentConfiguration();
        config.setDescription(name);
        when(agentStore.read(id, version)).thenReturn(config);
        when(policy.releasesNoCallerToken(config)).thenReturn(releasesNothing);
    }

    private static DocumentDescriptor descriptor(String id, int version, String name) {
        var descriptor = new DocumentDescriptor();
        descriptor.setName(name);
        descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + id + "?version=" + version));
        return descriptor;
    }

    @Test
    @DisplayName("names the agents whose current version releases no caller token, with id and version")
    void namesAffectedAgents() throws Exception {
        // The descriptor lags at v1; the check reads the live version.
        agent(LEGACY, 4, "legacy", true);
        agent(CURRENT, 2, "saved again", false);
        when(descriptorStore.readDescriptors(eq(CallerTokenChainStartupCheck.AGENT_TYPE), anyString(), eq(0), anyInt(), eq(false)))
                .thenReturn(List.of(descriptor(LEGACY, 1, "Platform Operator"), descriptor(CURRENT, 2, "Support bot")));

        assertEquals(List.of("Platform Operator (" + LEGACY + " v4)"), check.check());
    }

    @Test
    @DisplayName("pages through every agent, and survives one that cannot be read")
    void pagesAndSkipsUnreadable() throws Exception {
        List<DocumentDescriptor> fullPage = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            String id = String.format("%024x", 0xB000 + i);
            fullPage.add(descriptor(id, 1, "agent " + i));
            agent(id, 1, "agent " + i, false);
        }
        String broken = String.format("%024x", 0xC000);
        fullPage.set(7, descriptor(broken, 1, "broken"));
        when(agentStore.getCurrentResourceId(broken)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        agent(LEGACY, 1, "legacy", true);
        when(descriptorStore.readDescriptors(anyString(), anyString(), eq(0), anyInt(), eq(false))).thenReturn(fullPage);
        when(descriptorStore.readDescriptors(anyString(), anyString(), eq(1), anyInt(), eq(false)))
                .thenReturn(List.of(descriptor(LEGACY, 1, "second page")));

        assertEquals(List.of("second page (" + LEGACY + " v1)"), check.check());
    }

    @Test
    @DisplayName("names nothing when every chain may release its token")
    void quietWhenNothingIsAffected() throws Exception {
        agent(CURRENT, 1, "fine", false);
        when(descriptorStore.readDescriptors(anyString(), anyString(), eq(0), anyInt(), eq(false)))
                .thenReturn(List.of(descriptor(CURRENT, 1, "fine")));

        assertTrue(check.check().isEmpty());
        verify(policy).releasesNoCallerToken(any());
    }

    @Test
    @DisplayName("checks the descriptor type the agent store lists under")
    void agentTypeMatchesTheStore() {
        assertEquals("ai.labs.agent", CallerTokenChainStartupCheck.AGENT_TYPE);
    }

    /**
     * A-d3: after the upgrade a group's member turns run withheld, which also stops
     * CALLER_SUPPLIED connections and tools calling EDDI back; nothing named the
     * group before the first turn failed.
     */
    @Test
    @DisplayName("names the groups whose member turns run with the caller's credentials withheld")
    void namesWithheldGroups() throws Exception {
        String withheld = "0000000000000000000000b1";
        String released = "0000000000000000000000b2";
        var withheldGroup = new DocumentDescriptor();
        withheldGroup.setName("support team");
        withheldGroup.setResource(URI.create("eddi://ai.labs.group/groupstore/groups/" + withheld + "?version=1"));
        var releasedGroup = new DocumentDescriptor();
        releasedGroup.setName("admin team");
        releasedGroup.setResource(URI.create("eddi://ai.labs.group/groupstore/groups/" + released + "?version=1"));
        when(descriptorStore.readDescriptors(eq(CallerTokenChainStartupCheck.GROUP_TYPE), anyString(), eq(0), anyInt(), eq(false)))
                .thenReturn(List.of(withheldGroup, releasedGroup));
        when(policy.groupReleasesCallerTokens(withheld)).thenReturn(false);
        when(policy.groupReleasesCallerTokens(released)).thenReturn(true);

        assertEquals(List.of("support team (" + withheld + ")"), check.checkGroups());
        assertEquals("ai.labs.group", CallerTokenChainStartupCheck.GROUP_TYPE);
    }
}
