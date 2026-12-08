/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.datastore.IResourceStore;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;

/**
 * Lets a mocked {@link IAgentStore} answer
 * {@link IAgentStore#readCurrentOnPrimary} from the
 * {@code getCurrentResourceId} / {@code read} stubs a test already set up, so
 * the code under test reads "the primary" exactly as the test stubbed the
 * store. A stub that throws {@code ResourceNotFoundException} reads as "no
 * current version"; any other exception propagates as unreadable.
 */
public final class AgentStorePrimaryReads {

    private AgentStorePrimaryReads() {
    }

    public static void fromStubs(IAgentStore agentStore) {
        try {
            lenient().when(agentStore.readCurrentOnPrimary(anyString())).thenAnswer(invocation -> {
                String id = invocation.getArgument(0);
                IResourceStore.IResourceId current;
                AgentConfiguration configuration;
                try {
                    current = agentStore.getCurrentResourceId(id);
                    if (current == null || current.getVersion() == null) {
                        return null;
                    }
                    configuration = agentStore.read(id, current.getVersion());
                } catch (IResourceStore.ResourceNotFoundException e) {
                    return null;
                }
                return configuration == null ? null : new IAgentStore.CurrentAgent(current.getVersion(), configuration);
            });
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException(e);
        }
    }
}
