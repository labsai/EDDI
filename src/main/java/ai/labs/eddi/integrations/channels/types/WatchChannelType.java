/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels.types;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.integrations.channels.ChannelTypeDescriptor;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Map;

/**
 * The source watch: polls feeds and starts an agent turn or a group discussion
 * for what is new. Its settings are the typed {@code watch} block, not
 * {@code platformConfig}; the poller finds its integrations itself, so there
 * are no routing keys and nothing to observe.
 */
@ApplicationScoped
public class WatchChannelType implements ChannelTypeDescriptor {

    @Override
    public String id() {
        return WatchSettings.CHANNEL_TYPE;
    }

    @Override
    public List<String> validate(Map<String, String> platformConfig) {
        return platformConfig == null || platformConfig.isEmpty()
                ? List.of()
                : List.of("A watch integration is configured in its 'watch' block; platformConfig must be empty.");
    }

    @Override
    public boolean supportsObserveMode() {
        return false;
    }

    @Override
    public List<String> routingKeys(String resourceId, Map<String, String> platformConfig) {
        return List.of();
    }
}
