/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.mongo;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.groups.HandoffConfigValidator;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptPolicy;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptRule;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.GroupHandoffConfig;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The store's own refusal of a BACKLOG target, which covers writers that skip
 * the REST validation, and the round trip of what a ZIP or a database keeps.
 */
class ChannelIntegrationStoreBacklogTest {

    private static final String GROUP = "66aa00000000000000000001";

    private final JsonSerialization json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));

    private static ChannelIntegrationConfiguration config(String channelType) {
        var target = new ChannelTarget();
        target.setName("desk");
        target.setType(ChannelTarget.TargetType.BACKLOG);
        target.setTargetId(GROUP);
        var config = new ChannelIntegrationConfiguration();
        config.setName("Wire");
        config.setChannelType(channelType);
        config.setTargets(List.of(target));
        return config;
    }

    @ParameterizedTest
    @ValueSource(strings = {"slack", "discord", "teams", "webhook", "email"})
    void onlyAWatchMayStoreABacklogTarget(String channelType) {
        assertThrows(IllegalArgumentException.class, () -> ChannelIntegrationStore.requireBacklogOnlyOnWatch(config(channelType)));
        assertDoesNotThrow(() -> ChannelIntegrationStore.requireBacklogOnlyOnWatch(config("watch")));
    }

    @Test
    void theTargetTypeAndGroupIdSurviveARoundTrip() throws Exception {
        var read = json.deserialize(json.serialize(config("watch")), ChannelIntegrationConfiguration.class);

        assertEquals(ChannelTarget.TargetType.BACKLOG, read.getTargets().getFirst().getType());
        assertEquals(GROUP, read.getTargets().getFirst().getTargetId());
    }

    @Test
    void aTeamMayAcceptAWatchAndTheRuleSurvivesARoundTrip() throws Exception {
        var group = new AgentGroupConfiguration();
        group.setHandoffConfig(
                new GroupHandoffConfig(null, null, 0, 0, 0, null, new AcceptPolicy(List.of(new AcceptRule("watch:w-1", null, null)), 0, 0)));
        assertDoesNotThrow(() -> HandoffConfigValidator.validate(group));

        var read = json.deserialize(json.serialize(group), AgentGroupConfiguration.class);

        assertEquals("watch:w-1", read.getHandoffConfig().accept().from().getFirst().source());
    }

    @Test
    void theChannelTypeIsMatchedWithoutRegardToCase() {
        assertDoesNotThrow(() -> ChannelIntegrationStore.requireBacklogOnlyOnWatch(config("Watch")));
    }
}
