/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP-7.5: {@code dynamicAgents.allowedGroupTargets} through a real store, and a
 * group document written before the field existed. Both datastore tests run it.
 */
final class AllowedGroupTargetsRoundTrip {

    private static final String GROUP = "0123456789abcdef01234567";

    private AllowedGroupTargetsRoundTrip() {
    }

    private static AgentGroupConfiguration group(DynamicAgentConfig dynamic) {
        var config = new AgentGroupConfiguration();
        config.setName("Chapter lead");
        config.setStyle(DiscussionStyle.ROUND_TABLE);
        config.setMembers(List.of(new GroupMember("fedcba9876543210fedcba98", "Lead", 1, null)));
        config.setDynamicAgents(dynamic);
        return config;
    }

    static void assertRoundTrip(AgentGroupStore store, IDocumentBuilder documentBuilder) throws Exception {
        var dynamic = new DynamicAgentConfig();
        dynamic.setEnabled(true);
        dynamic.setAllowedGroupTargets(List.of(GROUP));
        IResourceStore.IResourceId id = store.create(group(dynamic));
        AgentGroupConfiguration read = store.read(id.getId(), id.getVersion());
        assertEquals(List.of(GROUP), read.getDynamicAgents().getAllowedGroupTargets());
        assertTrue(read.getDynamicAgents().isEnabled());

        // Without the field: stored and read back as absent.
        var plain = new DynamicAgentConfig();
        plain.setEnabled(true);
        IResourceStore.IResourceId plainId = store.create(group(plain));
        assertNull(store.read(plainId.getId(), plainId.getVersion()).getDynamicAgents().getAllowedGroupTargets());

        // A document written before the field existed loads, with the field absent.
        String legacy = """
                {"name":"Old","style":"ROUND_TABLE","members":[{"agentId":"fedcba9876543210fedcba98","displayName":"Lead"}],
                 "dynamicAgents":{"enabled":true,"allowDelegation":true,"maxDelegationDepth":2,
                 "allowedDelegationTargets":["aaaaaaaaaaaaaaaaaaaaaaaa"]}}
                """;
        AgentGroupConfiguration old = documentBuilder.build(new ObjectMapper().readValue(legacy, Map.class), AgentGroupConfiguration.class);
        IResourceStore.IResourceId oldId = store.create(old);
        AgentGroupConfiguration oldRead = store.read(oldId.getId(), oldId.getVersion());
        assertNull(oldRead.getDynamicAgents().getAllowedGroupTargets());
        assertEquals(2, oldRead.getDynamicAgents().getMaxDelegationDepth());
        assertEquals(List.of("aaaaaaaaaaaaaaaaaaaaaaaa"), oldRead.getDynamicAgents().getAllowedDelegationTargets());
    }
}
