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
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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
        String blocker = "agent 0000000000000000000000a9 version 3 (deployed) was saved before the upgrade";
        when(policy.groupWithholdingBlockers(withheld)).thenReturn(List.of(blocker));
        when(policy.groupWithholdingBlockers(released)).thenReturn(List.of());

        // Named with what blocks it: an older version of a seat that is still deployed
        // is otherwise invisible, and re-saving the agent does not retire it.
        assertEquals(List.of("support team (" + withheld + "): " + blocker), check.checkGroups());
        assertEquals("ai.labs.group", CallerTokenChainStartupCheck.GROUP_TYPE);
    }

    @Test
    @DisplayName("names at most a handful of blockers per group and counts the rest")
    void capsTheBlockersNamedPerGroup() throws Exception {
        String withheld = "0000000000000000000000b1";
        var withheldGroup = new DocumentDescriptor();
        withheldGroup.setName("support team");
        withheldGroup.setResource(URI.create("eddi://ai.labs.group/groupstore/groups/" + withheld + "?version=1"));
        when(descriptorStore.readDescriptors(eq(CallerTokenChainStartupCheck.GROUP_TYPE), anyString(), eq(0), anyInt(), eq(false)))
                .thenReturn(List.of(withheldGroup));
        List<String> blockers = new ArrayList<>();
        for (int i = 0; i < CallerTokenChainStartupCheck.MAX_BLOCKERS_NAMED + 2; i++) {
            blockers.add("blocker " + i);
        }
        when(policy.groupWithholdingBlockers(withheld)).thenReturn(blockers);

        String entry = check.checkGroups().getFirst();
        assertTrue(entry.endsWith("blocker " + (CallerTokenChainStartupCheck.MAX_BLOCKERS_NAMED - 1) + " and 2 more"), entry);
    }

    /**
     * The sweep runs on its own thread, and a hand-off to another thread carries
     * the organisation binding only when it is wrapped: it must read for the
     * organisation the startup thread is bound to.
     */
    @Test
    @DisplayName("the sweep runs off the startup thread, under that thread's organisation binding")
    void sweepRunsOffTheStartupThreadUnderItsOrganisation() throws Exception {
        when(policy.isActive()).thenReturn(true);
        var swept = new CountDownLatch(1);
        var sweepThread = new AtomicReference<Thread>();
        var sweepOrganisation = new AtomicReference<Optional<OrgId>>();
        when(descriptorStore.readDescriptors(eq(CallerTokenChainStartupCheck.GROUP_TYPE), anyString(), eq(0), anyInt(), eq(false)))
                .thenAnswer(invocation -> {
                    sweepThread.set(Thread.currentThread());
                    sweepOrganisation.set(OrgContext.current());
                    swept.countDown();
                    return List.of();
                });

        OrgContext.runAs(OrgId.DEFAULT, () -> check.onStart(null));

        assertTrue(swept.await(10, TimeUnit.SECONDS), "agents first, then groups");
        assertNotSame(Thread.currentThread(), sweepThread.get());
        assertTrue(sweepThread.get().isVirtual());
        assertEquals(Optional.of(OrgId.DEFAULT), sweepOrganisation.get(), "the binding of the thread that started the sweep");
    }
}
