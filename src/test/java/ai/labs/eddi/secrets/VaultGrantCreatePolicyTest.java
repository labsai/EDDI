/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.ClusterPresence;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Review of #1618: a create that only warns about a deployed agent left off its
 * grant relies on the resolver's check at resolution, which holds only on a
 * node that enforces. The warning is therefore allowed only when the operator
 * asserts that every node enforces and no live cluster member says otherwise.
 */
@DisplayName("when a secret create may warn instead of refusing")
class VaultGrantCreatePolicyTest {

    private ClusterConfig clusterConfig;
    private ClusterPresence presence;
    private Instance<ClusterPresence> presenceInstance;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        clusterConfig = mock(ClusterConfig.class);
        presence = mock(ClusterPresence.class);
        presenceInstance = mock(Instance.class);
        when(presenceInstance.get()).thenReturn(presence);
    }

    private VaultGrantCreatePolicy policy(String mode, boolean asserted) {
        return new VaultGrantCreatePolicy(mode, asserted, clusterConfig, presenceInstance);
    }

    private static Map<String, Object> member(String node, Object mode) {
        return mode == null ? Map.of("node", node) : Map.of("node", node, VaultGrantCreatePolicy.PRESENCE_FIELD, mode);
    }

    @Test
    @DisplayName("refuses unless the operator asserts that every node enforces — the default")
    void refusesWithoutTheAssertion() {
        String why = policy("enforce", false).whyCreatesMustRefuse();

        assertNotNull(why);
        assertTrue(why.contains(VaultGrantCreatePolicy.PROPERTY), why);
        verifyNoInteractions(presence);
    }

    @Test
    @DisplayName("a single node with the assertion may warn")
    void singleNodeWithTheAssertionWarns() {
        when(clusterConfig.isNats()).thenReturn(false);

        assertNull(policy("enforce", true).whyCreatesMustRefuse());
        verifyNoInteractions(presence);
    }

    @Test
    @DisplayName("a cluster whose every live member advertises enforce may warn")
    void clusterAllEnforcingWarns() {
        when(clusterConfig.isNats()).thenReturn(true);
        when(presence.currentMembersStrict()).thenReturn(List.of(member("node-1", "enforce"), member("node-2", "enforce")));

        assertNull(policy("enforce", true).whyCreatesMustRefuse());
    }

    @Test
    @DisplayName("a member in warn, or one that advertises nothing (an earlier version), keeps the refusal despite the assertion")
    void laggingMemberRefuses() {
        when(clusterConfig.isNats()).thenReturn(true);
        when(presence.currentMembersStrict()).thenReturn(List.of(member("node-1", "enforce"), member("node-2", "warn")));
        String why = policy("enforce", true).whyCreatesMustRefuse();
        assertNotNull(why);
        assertTrue(why.contains("node-2=warn"), why);

        when(presence.currentMembersStrict()).thenReturn(List.of(member("node-1", "enforce"), member("node-3", null)));
        why = policy("enforce", true).whyCreatesMustRefuse();
        assertNotNull(why);
        assertTrue(why.contains("node-3=not advertised"), why);
    }

    @Test
    @DisplayName("a member list that cannot be read, or an empty one, keeps the refusal")
    void unknownMembershipRefuses() {
        when(clusterConfig.isNats()).thenReturn(true);
        when(presence.currentMembersStrict()).thenThrow(new ClusterUnavailableException("NATS unreachable"));
        assertNotNull(policy("enforce", true).whyCreatesMustRefuse());

        ClusterPresence empty = mock(ClusterPresence.class);
        when(presenceInstance.get()).thenReturn(empty);
        when(empty.currentMembersStrict()).thenReturn(List.of());
        assertNotNull(policy("enforce", true).whyCreatesMustRefuse());
    }

    @Test
    @DisplayName("each node advertises its own mode in its presence record")
    @SuppressWarnings("unchecked")
    void advertisesItsMode() {
        policy("warn", true).startCluster();

        ArgumentCaptor<Supplier<Map<String, Object>>> contributed = ArgumentCaptor.forClass(Supplier.class);
        verify(presence).contribute(contributed.capture());
        assertEquals(Map.of(VaultGrantCreatePolicy.PRESENCE_FIELD, "warn"), contributed.getValue().get());
    }
}
